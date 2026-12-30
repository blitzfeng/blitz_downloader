package com.blitz.core.nas

import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.window.DialogWindowProvider
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.*

private enum class AccountAction(val progress: String) {
    Read("正在读取本机账号…"),
    Login("正在验证 VPS 身份、登记设备并获取家庭配置…"),
    Refresh("正在更新家庭授权…"),
    Logout("正在断开家庭连接并清除本机登录…"),
}

/** 宿主提供标题与纵向滚动。仅在共享账号保存、刷新或退出成功后通知宿主切换作用域。 */
@Composable
fun PersonalNasSettings(allowManagement: Boolean = true, onRead: (PersonalIdentity?) -> Unit = {}, onChanged: (PersonalIdentity?) -> Unit = {}) {
    val context = LocalContext.current
    val service = remember(context) { PersonalNas.get(context) }
    val changed by rememberUpdatedState(onChanged)
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var action by remember { mutableStateOf<AccountAction?>(AccountAction.Read) }
    var progress by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var identity by remember { mutableStateOf<PersonalIdentity?>(null) }
    var managing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    suspend fun perform(request: AccountAction, operation: suspend () -> PersonalIdentity?) {
        try {
            val saved = operation()
            currentCoroutineContext().ensureActive()
            identity = saved
            editing = saved == null
            if (request == AccountAction.Read) onRead(saved) else changed(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PersonalFailure) {
            failure = e.hint
        } catch (_: Exception) {
            failure = "操作未完成，请检查网络和本机存储后重试。"
        } finally {
            action = null
            job = null
        }
    }

    fun start(request: AccountAction, operation: suspend () -> PersonalIdentity?) {
        if (action != null) return
        focus.clearFocus()
        confirmLogout = false
        failure = null
        progress = ""
        action = request
        val task = scope.launch(start = CoroutineStart.LAZY) { perform(request, operation) }
        job = task
        task.start()
    }

    LaunchedEffect(service) { perform(AccountAction.Read) { service.current() } }

    val enabled = action == null
    val button = Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
        val account = identity
        LoopbackStatus()
        if (managing && account?.owner == true && allowManagement) {
            OwnerDevices(account, service, close = { managing = false }, verify = {
                managing = false
                editing = true
            }, refreshLocal = {
                managing = false
                start(AccountAction.Refresh) { service.refresh() }
            })
        } else if (editing) {
            // 包括 TextField 内部编辑状态在内，均不写入导航栈或 Activity 快照。
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                PersonalLogin(account, enabled, cancel = {
                    focus.clearFocus()
                    editing = false
                    failure = null
                }) { site, user, password, otp, name ->
                    start(AccountAction.Login) { service.login(site, user, password, otp, name) { progress = it } }
                }
            }
        } else if (confirmLogout) {
            Text("退出本机个人账号？", style = MaterialTheme.typography.titleMedium)
            Text("将清除本机登录，保留隔离的历史、离线资料与手动配置。其他设备不受影响。离线退出不会远程撤销设备。")
            TextButton({ confirmLogout = false }, modifier = button) { Text("取消") }
            Button({ start(AccountAction.Logout) { service.logout(); null } }, modifier = button) {
                Text("确认退出")
            }
        } else if (account != null) {
            PersonalStatus(account, allowManagement)
            if (account.owner && allowManagement) {
                Button({ failure = null; managing = true }, button, enabled) { Text("管理家庭设备") }
            }
            Button({ start(AccountAction.Refresh) { service.refresh() } }, button, enabled) { Text("刷新家庭授权") }
            OutlinedButton({ failure = null; editing = true }, button, enabled) { Text("重新登录或切换账号") }
            TextButton({ failure = null; confirmLogout = true }, button, enabled) { Text("退出个人账号") }
        } else if (enabled) {
            // 本机密文损坏时不将未知状态视为已退出。
            Button({ start(AccountAction.Read) { service.current() } }, button) { Text("重新读取账号") }
            TextButton({ confirmLogout = true; failure = null }, button) { Text("清除本机个人登录") }
        }
        val status = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        failure?.let { Text(it, status, color = MaterialTheme.colorScheme.error) }
        action?.let { pending ->
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(progress.ifEmpty { pending.progress }, status, style = MaterialTheme.typography.bodyMedium)
            if (pending == AccountAction.Login || pending == AccountAction.Refresh) {
                TextButton({ job?.cancel() }, modifier = button) { Text("取消操作") }
            }
        }
    }
}

@Composable
private fun PersonalLogin(
    current: PersonalIdentity?, enabled: Boolean, cancel: () -> Unit,
    submit: (String, String, String, String, String) -> Unit,
) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: LocalActivity.current?.window
    DisposableEffect(window) {
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val added = window != null && window.attributes.flags and secure == 0
        if (added) window?.addFlags(secure)
        onDispose { if (added) window?.clearFlags(secure) }
    }
    var site by remember { mutableStateOf(current?.vps?.toString().orEmpty()) }
    var username by remember { mutableStateOf("") }
    var name by remember { mutableStateOf(Build.MODEL.take(48).ifBlank { "本机" }) }
    var password by remember(site, username) { mutableStateOf("") }
    var otp by remember(site, username, password) { mutableStateOf("") }
    var confirming by remember { mutableStateOf(false) }
    val editable = enabled && !confirming
    val insecure = site.isNotBlank() && !site.trim().startsWith("https://", ignoreCase = true)
    val button = Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget)
    Text("VPS OpenList 登录", style = MaterialTheme.typography.titleMedium)
    Text("使用指定的读写账号登录为家庭所有者，或使用已绑定的只读账号。密码与动态口令仅用于本次登录。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    AccountField("VPS 地址", site, editable, KeyboardType.Uri) { site = it }
    if (insecure) Text("VPS 地址必须以 https:// 开头。", color = MaterialTheme.colorScheme.error)
    AccountField("OpenList 账号", username, editable, KeyboardType.Text) { username = it }
    AccountField("设备名称", name, editable, KeyboardType.Text) { name = it }
    AccountField("登录密码", password, editable, KeyboardType.Password) { password = it }
    AccountField("动态口令（可选）", otp, editable, KeyboardType.NumberPassword, last = true) { otp = it }

    fun login() {
        submit(site.trim(), username.trim(), password, otp.trim(), name.trim())
        password = ""
        otp = ""
        confirming = false
    }
    if (confirming) {
        Text("确认替换账号 ID ${current?.accountId} 的本机登录？更换账号时会保留设备指纹，清除本机原有的家庭备份写权。原账号的数据与任务会单独保留。")
        TextButton({ confirming = false }, button) { Text("返回修改") }
        Button(::login, button) { Text("确认切换") }
    } else {
        Text("启用个人账号后将暂停使用原手动配置。退出后可恢复。", style = MaterialTheme.typography.bodySmall)
        Button({
            if (current == null) login() else confirming = true
        }, button, enabled = enabled && !insecure && site.isNotBlank() && username.isNotBlank() &&
            name.isNotBlank() && password.isNotEmpty()) {
            Text(if (current == null) "登录并启用个人账号" else "切换账号")
        }
    }
    if (current != null) TextButton(cancel, button, enabled) { Text("取消切换") }
}

@Composable
private fun AccountField(
    label: String, value: String, enabled: Boolean, type: KeyboardType, last: Boolean = false,
    change: (String) -> Unit,
) {
    val secret = type == KeyboardType.Password || type == KeyboardType.NumberPassword
    val focus = LocalFocusManager.current
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), enabled = enabled, label = { Text(label) },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false,
            imeAction = if (last) ImeAction.Done else ImeAction.Next),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
}

@Composable
private fun PersonalStatus(account: PersonalIdentity, allowManagement: Boolean) {
    val context = LocalContext.current
    val status by remember(context) { NasTransport.get(context).status }.collectAsState()
    Text(if (account.owner) "家庭所有者 · 账号 ID ${account.accountId}" else "家庭成员 · 账号 ID ${account.accountId}",
        style = MaterialTheme.typography.titleMedium)
    Text(account.vps.toString(), style = MaterialTheme.typography.bodyMedium)
    Text("本机已登记 · 设备指纹 ${account.fingerprint}", style = MaterialTheme.typography.bodyMedium)
    Text(if (account.ready) "家庭配置已就绪" else "家庭授权尚未就绪，请稍后刷新。")
    if (account.ready) {
        Text(if (account.p2p) "优先局域网，外网直连已配置" else "仅局域网可用，外网直连尚未就绪")
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Text(if (account.backup) "已获家庭备份授权，上传需手动发起。" else "家庭只读访问，未授予备份写权。")
    }
    if (!account.owner || !allowManagement) {
        Text("可在手机上登录家庭所有者账号，管理设备和备份权限。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
