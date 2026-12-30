package com.blitz.core.nas

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsSwitchRow
import kotlinx.coroutines.*

/** null 表示正在编辑草稿，空串表示未配置。宿主不能把未保存的修改当作清除操作。 */
@Composable
fun NasSettings(clearLogin: (suspend () -> Unit)? = null, onSiteChanged: (String?) -> Unit = {}) {
    val context = LocalContext.current
    val transport = remember { NasTransport.get(context) }
    val updated by rememberUpdatedState(onSiteChanged)
    val scope = rememberCoroutineScope()
    val status by transport.status.collectAsState()
    var site by remember { mutableStateOf("") }
    var profile by remember { mutableStateOf<EasyTierProfile?>(null) }
    var p2p by remember { mutableStateOf(false) }
    var mobile by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var damaged by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var testing by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Uri?>(null) }
    var picking by remember { mutableStateOf(false) }
    // 重建时仅保存导入标志和错误类型，不把文件、URI 或组网密钥写入 Bundle。
    var pendingImport by rememberSaveable { mutableStateOf(false) }
    var importError by rememberSaveable { mutableStateOf<NasProfileImport.Error?>(null) }
    var imported by remember { mutableStateOf(false) }
    val enabled = job == null && !loading && selected == null && !picking
    val supported = BuildConfig.EASYTIER_PACKAGED && android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a")

    fun show(config: HomeConfig?) {
        site = config?.site?.toString().orEmpty()
        profile = config?.profile
        p2p = config?.allowP2p == true
        mobile = config?.selectMobile == true
        address = (config?.customAddress ?: transport.node.address).toString()
        damaged = false
        updated(site)
    }

    LaunchedEffect(transport) {
        try {
            show(transport.settings())
        } catch (failure: NasFailure) {
            damaged = true
            updated("")
            notice = failure.reason.hint
        } finally {
            loading = false
        }
    }

    fun perform(action: suspend () -> Unit) {
        notice = ""
        confirm = false
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                action()
            } catch (e: CancellationException) {
                notice = "已取消"
                throw e
            } catch (e: NasFailure) {
                notice = e.joinDiagnostics?.summary() ?: e.reason.hint
            } catch (_: Exception) {
                notice = "请核对 HTTPS 站点、节点尾号和家庭 TOML 文件"
            } finally {
                testing = false
                job = null
            }
        }
        job = task
        task.start()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        picking = false
        val data = result.data
        val clip = data?.clipData
        selected = if (result.resultCode != Activity.RESULT_OK || (clip?.itemCount ?: 0) > 1) null
        else data?.data ?: clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
        if (selected == null) importError = NasProfileImport.Error.NO_FILE
    }

    fun beginImport() {
        notice = ""
        confirm = false
        pendingImport = true
        importError = null
    }

    fun pick(action: String) {
        beginImport()
        try {
            val request = Intent(action).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            picker.launch(if (action == Intent.ACTION_GET_CONTENT)
                Intent.createChooser(request, "选择可读取配置的文件管理器") else request)
            picking = true
        } catch (_: ActivityNotFoundException) {
            importError = NasProfileImport.Error.NO_PICKER
        } catch (_: SecurityException) {
            importError = NasProfileImport.Error.PERMISSION
        }
    }

    fun applyImport(result: NasProfileImport) {
        when (result) {
            is NasProfileImport.Success -> {
                profile = result.profile
                p2p = true
                imported = true
                importError = null
                notice = "已导入，请保存家庭连接"
            }
            is NasProfileImport.Error -> importError = result
        }
    }

    fun pasteProfile() {
        beginImport()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        // 仅接受用户主动粘贴的纯文本，不通过剪贴板的 URI 再次访问文件。
        val text = try {
            clipboard?.primaryClip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text
        } catch (_: SecurityException) {
            importError = NasProfileImport.Error.CLIPBOARD
            return
        }
        val result = readNasText(text)
        applyImport(result)
        if (result !is NasProfileImport.Success || clipboard == null || text == null) return
        try {
            val current = clipboard.primaryClip
            if (current == null) {
                notice += "。请检查并手动清除剪贴板"
            } else if (current.itemCount == 1 && text.toString() == current.getItemAt(0).text?.toString()) {
                if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        } catch (_: SecurityException) {
            notice += "。请手动清除剪贴板"
        }
    }

    // 车机可能在打开文件管理器后回收页面。先恢复旧设置，再应用选中的文件。
    LaunchedEffect(loading, selected) {
        val uri = selected ?: return@LaunchedEffect
        if (loading) return@LaunchedEffect
        applyImport(withContext(Dispatchers.IO) {
            readNasProfile { context.contentResolver.openInputStream(uri) }
        })
        selected = null
    }

    val error = importError ?: if (pendingImport && !imported && selected == null && !picking && !loading)
        NasProfileImport.Error.INTERRUPTED else null
    val canSave = enabled && !damaged && error == null
    fun save(test: Boolean) = perform {
        val config = HomeConfig(siteAddress(site), profile, p2p, mobile && p2p,
            if (p2p) address.toInt().takeUnless { it == transport.node.address } else null)
        transport.replace(config)
        pendingImport = false
        imported = false
        show(config)
        notice = "已保存家庭连接"
        if (test) {
            testing = true
            transport.withLease(config.site, NasUse.OPENLIST) { it.guard() }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
        Text("家庭连接", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(site, {
            site = it
            // 草稿未保存时，宿主暂停账号测试，防止将新密码提交到上一个站点。
            updated(null)
            notice = "请保存连接后再登录家庭站点"
        }, modifier = Modifier.fillMaxWidth(),
            label = { Text("HTTPS 站点根地址") }, placeholder = { Text("https://nas.example.org:5245/") },
            singleLine = true, enabled = enabled && !damaged)
        Text("在 Wi-Fi 下先验证家庭局域网，测试连接不会提交账号。", style = MaterialTheme.typography.bodySmall)
        if (!supported) {
            Text(NasError.NATIVE.hint, style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            OutlinedButton({ pick(Intent.ACTION_OPEN_DOCUMENT) }, enabled = supported && enabled && !damaged) {
                Text(if (profile == null) "导入 EasyTier 配置" else "更换 EasyTier 配置")
            }
            TextButton({ pick(Intent.ACTION_GET_CONTENT) }, enabled = supported && enabled && !damaged) {
                Text("兼容选择")
            }
        }
        if (supported) {
            TextButton({ pasteProfile() }, enabled = enabled && !damaged) {
                Text("粘贴 TOML 全文")
            }
            Text("仅点击时读取剪贴板。导入成功后清除当前配置文本，请勿开启跨设备剪贴板同步。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selected != null) {
            Text("正在读取 EasyTier 配置…")
        } else if (error != null) {
            Text(error.hint, color = MaterialTheme.colorScheme.error)
            TextButton({
                importError = null
                pendingImport = imported
            }, enabled = enabled) {
                Text(if (profile == null) "暂时仅用局域网" else "保留原配置")
            }
        }
        if (profile != null) {
            SettingsSwitchRow("允许外网组网", "局域网不可用时尝试家庭直连，最长等待 210 秒",
                p2p, enabled = enabled && (supported || p2p)) { p2p = it }
            if (p2p) {
                SettingsSwitchRow("指定移动网络", "仅在非 Wi-Fi 下为组网选网，需要系统和 VPN 允许",
                    mobile, enabled = enabled) { mobile = it }
                OutlinedTextField(address, { address = it }, modifier = Modifier.fillMaxWidth(),
                    label = { Text("虚拟地址尾号") }, singleLine = true, enabled = enabled,
                    supportingText = { Text("本应用默认 ${transport.node.address}。其他设备请使用未占用的 11–254，避免冲突。") })
            }
        }
        LoopbackStatus()
        if (error == null && !imported && selected == null) Text(status, style = MaterialTheme.typography.bodyMedium)
        if (notice.isNotEmpty() && notice != status) Text(notice, style = MaterialTheme.typography.bodySmall)
        if (testing) {
            OutlinedButton({ job?.cancel() }) { Text("取消测试") }
        } else if (confirm) {
            Text(if (clearLogin != null) "将断开家庭连接并清除本机家庭站点、组网密钥和家庭登录凭据。"
                else "将断开家庭连接并清除本机家庭站点和组网密钥。备份账号请在下方单独清除授权。",
                style = MaterialTheme.typography.bodyMedium)
            Row {
                TextButton({ confirm = false }) { Text("取消") }
                TextButton({ perform {
                    transport.disconnect()
                    clearLogin?.invoke()
                    transport.replace(null)
                    importError = null
                    pendingImport = false
                    imported = false
                    show(null)
                    notice = "家庭连接已清除"
                } }) {
                    Text("确认清除", color = MaterialTheme.colorScheme.error)
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                Button({ save(false) }, enabled = canSave) { Text("保存连接") }
                OutlinedButton({ save(true) }, enabled = canSave) { Text("保存并测试") }
            }
            Row {
                TextButton({ transport.disconnect() }, enabled = enabled) { Text("断开连接") }
                TextButton({ confirm = true }, enabled = enabled) { Text("清除连接配置") }
            }
        }
    }
}
