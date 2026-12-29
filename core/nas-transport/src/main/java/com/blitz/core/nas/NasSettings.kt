package com.blitz.core.nas

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsSwitchRow
import kotlinx.coroutines.*
import okio.buffer
import okio.source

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
    val enabled = job == null && !loading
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
                notice = e.reason.hint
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
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform {
            profile = withContext(Dispatchers.IO) {
                requireNotNull(context.contentResolver.openInputStream(uri)).source().buffer().use {
                    require(!it.request(65537))
                    EasyTierProfile.parse(it.readUtf8())
                }
            }
            p2p = true
            notice = "已导入，请保存家庭连接"
        }
    }

    fun save(test: Boolean) = perform {
        val config = HomeConfig(siteAddress(site), profile, p2p, mobile && p2p,
            if (p2p) address.toInt().takeUnless { it == transport.node.address } else null)
        transport.replace(config)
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
        OutlinedButton({ picker.launch(arrayOf("*/*")) }, enabled = supported && enabled && !damaged) {
            Text(if (profile == null) "导入 EasyTier 配置" else "更换 EasyTier 配置")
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
        Text(status, style = MaterialTheme.typography.bodyMedium)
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
                    show(null)
                    notice = "家庭连接已清除"
                } }) {
                    Text("确认清除", color = MaterialTheme.colorScheme.error)
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                Button({ save(false) }, enabled = enabled && !damaged) { Text("保存连接") }
                OutlinedButton({ save(true) }, enabled = enabled && !damaged) { Text("保存并测试") }
            }
            Row {
                TextButton({ transport.disconnect() }, enabled = enabled) { Text("断开连接") }
                TextButton({ confirm = true }, enabled = enabled) { Text("清除连接配置") }
            }
        }
    }
}
