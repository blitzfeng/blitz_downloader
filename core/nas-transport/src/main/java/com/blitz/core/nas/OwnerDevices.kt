package com.blitz.core.nas

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.*
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal enum class DeviceAction(val wire: String, val label: String) {
    Grant("grant", "允许备份"), Withdraw("withdraw", "收回备份权限"), Revoke("revoke", "撤销设备")
}

internal data class ManagedDevice(
    val id: String, val name: String, val downloader: Boolean, val fingerprint: String,
    val created: Long, val revision: Long, val backup: Boolean, val state: String, val self: Boolean,
) {
    val title get() = listOfNotNull(if (self) "本机" else null, if (downloader) "下载器" else "东看看", name)
        .joinToString(" · ")
    val status get() = when (state) {
        "revoking" -> "撤销中，正在等待家庭端确认"
        "revoked" -> "已撤销"
        "pending" -> "等待家庭端确认"
        else -> if (backup) "可备份至 /BlitzDownloader" else "家庭只读"
    }
    fun actions(): List<DeviceAction> = buildList {
        if (state == "active" && downloader) add(if (backup) DeviceAction.Withdraw else DeviceAction.Grant)
        if (!self && state in listOf("active", "pending")) add(DeviceAction.Revoke)
    }
}

internal data class DeviceChange(val device: ManagedDevice, val action: DeviceAction, val operation: String = nonce())

internal data class DeviceList(val devices: List<ManagedDevice>, val fresh: Boolean) {
    companion object {
        fun parse(response: JSONObject, local: String): DeviceList {
            val rows = response.getJSONArray("devices")
            val devices = List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                val id = row.getString("id")
                val app = row.getString("app")
                val state = row.getString("state")
                require(app in setOf("watch", "downloader") && row.getString("root") == "/BlitzDownloader")
                require(state in setOf("pending", "active", "revoking", "revoked"))
                ManagedDevice(id, row.getString("name"), app == "downloader", row.getString("fingerprint"),
                    row.getLong("created"), row.getLong("revision"), row.getBoolean("backup"), state, id == local)
            }
            require(devices.count { it.self } == 1 && devices.distinctBy { it.id }.size == devices.size)
            return DeviceList(devices.sortedByDescending { it.self }, response.getBoolean("fresh"))
        }
    }
}

@Composable
internal fun OwnerDevices(
    account: PersonalIdentity, service: PersonalNas, close: () -> Unit,
    verify: () -> Unit, refreshLocal: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val button = Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget)
    var list by remember { mutableStateOf<DeviceList?>(null) }
    var confirm by remember { mutableStateOf<DeviceChange?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    suspend fun load(change: DeviceChange? = null) {
        busy = true
        error = null
        notice = null
        confirm = null
        try {
            var result = service.devices(account, change)
            list = result
            if (change != null) {
                // 只轮询列表，不重发变更。家庭端失联时保留待确认状态。
                for (attempt in 1..5) {
                    if (result.devices.none { it.id == change.device.id && it.state in setOf("pending", "revoking") }) break
                    delay(2200)
                    result = service.devices(account)
                    list = result
                }
                val target = result.devices.single { it.id == change.device.id }
                notice = target.title + " · " + target.status
                if (target.self && target.state == "active") refreshLocal()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PersonalFailure) {
            list = null
            error = e.hint + if (change == null) "" else " 请刷新列表核实操作结果。"
        } finally {
            busy = false
        }
    }

    LaunchedEffect(account) { load() }
    Text("管理家庭设备", style = MaterialTheme.typography.titleMedium)
    val pending = confirm
    if (pending != null) {
        val device = pending.device
        Text(device.title)
        Text("设备指纹 ${device.fingerprint}")
        Text(when (pending.action) {
            DeviceAction.Grant -> "允许此安装向 /BlitzDownloader 备份？授权后仍需手动开始备份。"
            DeviceAction.Withdraw -> "收回此安装的备份权限？已备份的文件会保留。"
            DeviceAction.Revoke -> "撤销后此安装无法重新登录或访问家庭 NAS。此操作无法撤回，请先核对设备指纹。"
        })
        TextButton({ confirm = null }, button) { Text("取消") }
        Button({ scope.launch { load(pending) } }, button, enabled = !busy) { Text("确认" + pending.action.label) }
        return
    }
    TextButton(close, button, enabled = !busy) { Text("返回个人账号") }
    if (busy) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(if (list == null) "正在核验所有者身份…" else "正在等待家庭端确认…")
    }
    notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    val current = list
    if (current?.fresh == false || error != null) {
        if (current != null) Text("修改权限前请重新登录所有者账号，验证有效期为 5 分钟。")
        Button(verify, button, enabled = !busy) { Text("重新登录所有者账号") }
    }
    OutlinedButton({ scope.launch { load() } }, button, enabled = !busy) { Text("刷新设备列表") }
    current?.devices?.forEach { device ->
        HorizontalDivider()
        Text(device.title, style = MaterialTheme.typography.titleSmall)
        Text("设备指纹 ${device.fingerprint}", style = MaterialTheme.typography.bodyMedium)
        Text("登记于 " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(Date(device.created * 1000)), style = MaterialTheme.typography.bodySmall)
        Text(device.status)
        if (current.fresh) {
            device.actions().forEach { action ->
                TextButton({ confirm = DeviceChange(device, action) }, button, enabled = !busy) {
                    if (action == DeviceAction.Revoke) Text(action.label, color = MaterialTheme.colorScheme.error)
                    else Text(action.label)
                }
            }
        }
    }
}
