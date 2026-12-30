package com.blitzfeng.blitzwatch.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.blitzwatch.data.connection.Publication
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsRow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal val ConnectionState.summary get() = when {
    step == Step.RESTORE -> "正在读取本机配置"
    locked -> "请重新登录 OpenList"
    saved != null -> "已配置视频库 · ${saved.libraryId}"
    personalSite != null -> "尚未选择 VPS 视频库"
    else -> "尚未配置媒体库"
}

internal val ConnectionState.personalSummary get() = when {
    personalSite != null -> "管理家庭访问 · $personalSite"
    else -> "登录 VPS OpenList，自动获取家庭 NAS 配置"
}

internal val Publication.description get() =
    "第 $sequence 版 · " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(completedAt))

@Composable
internal fun ConnectionScreen(
    state: ConnectionState, editor: ConnectionEditor, car: Boolean,
    configureNas: (() -> Unit)? = null, configurePersonal: () -> Unit = {}, onBack: () -> Unit,
) {
    val personal = state.personalSite != null
    var pairing by remember(personal) { mutableStateOf(false) }
    if (pairing) {
        ReceiveScreen(state, editor, onManual = { pairing = false }, onBack = onBack)
        return
    }
    val focus = LocalFocusManager.current
    val back = {
        focus.clearFocus()
        when (state.step) {
            Step.CONFIRM -> editor.cancelConfirmation()
            Step.SAVING -> Unit
            else -> {
                editor.leave()
                onBack()
            }
        }
    }
    BackHandler(onBack = back)
    val scroll = rememberScrollState()
    LaunchedEffect(state.step, state.problem) {
        when {
            state.step == Step.SAVED -> scroll.scrollTo(0)
            state.problem != null || state.step == Step.READY || state.step == Step.CONFIRM ||
                state.step == Step.CHOOSE -> scroll.animateScrollTo(scroll.maxValue)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val wide = car && maxWidth > maxHeight && maxWidth >= 840.dp * LocalDensity.current.fontScale
        Column(
            Modifier.widthIn(max = if (wide) 960.dp else if (car) 640.dp else 560.dp).fillMaxWidth()
                .verticalScroll(scroll).heightIn(min = maxHeight)
                .padding(horizontal = BlitzSpacing.content, vertical = BlitzSpacing.inline),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = back, enabled = state.step != Step.SAVING, modifier = Modifier.size(BlitzSpacing.touchTarget)) {
                        Icon(painterResource(R.drawable.ic_back), contentDescription = "返回")
                    }
                    Text("网盘配置", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold)
                }
                SettingsRow("个人账号", state.personalSummary, enabled = state.editable && !state.checking) {
                    focus.clearFocus()
                    editor.leave()
                    configurePersonal()
                }
                if (configureNas != null && !personal) {
                    SettingsRow("家庭 NAS", "单独配置家庭短视频、合集和家庭视频", enabled = state.editable && !state.checking) {
                        focus.clearFocus()
                        editor.leave()
                        configureNas()
                    }
                }
                if (personal) {
                    Hint("家庭 NAS 不依赖 VPS 视频库。退出个人账号后可使用原手动配置或扫码配对。")
                } else SettingsRow("手机扫码配置", "使用手机下载器发送站点和视频库",
                    enabled = state.editable && !state.checking) {
                    focus.clearFocus()
                    editor.leave()
                    pairing = true
                }
                if (state.locked) {
                    Text(Problem.UNLOCK.hint, color = MaterialTheme.colorScheme.error)
                } else if (state.saved != null) {
                    Surface(shape = MaterialTheme.shapes.medium) {
                        SettingsRow(
                            state.summary, "账号 ID ${state.saved.accountId} · ${state.saved.site}\n使用已保存会话重新检查",
                            enabled = state.editable && !state.checking,
                        ) {
                            focus.clearFocus()
                            editor.test(recheck = true)
                        }
                    }
                }
                if (!wide && !personal) LoginFields(state, editor, Modifier.fillMaxWidth())
            }
            if (wide && !personal) {
                Row(Modifier.padding(top = BlitzSpacing.cardGap), verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.content)) {
                    LoginFields(state, editor, Modifier.weight(1f))
                    ConnectionResults(state, editor, Modifier.weight(1f))
                }
            } else {
                ConnectionResults(state, editor, Modifier.fillMaxWidth().padding(top = BlitzSpacing.cardGap))
            }
        }
    }
}

@Composable
private fun LoginFields(state: ConnectionState, editor: ConnectionEditor, modifier: Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(BlitzSpacing.content), verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
            Text(if (state.saved == null) "OpenList · 手动登录" else "OpenList · 重新登录",
                style = MaterialTheme.typography.titleMedium)
            Hint("使用普通只读账号。测试会读取所选库的展示索引，不下载视频。")
            // TextField 内部状态也不写入导航栈或 Activity 的实例快照。
            CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                LoginField("服务地址", state.address, state.editable, KeyboardType.Uri) { editor.edit(address = it) }
                LoginField("普通账号", state.username, state.editable, KeyboardType.Text) { editor.edit(username = it) }
                LoginField("密码", state.password, state.editable, KeyboardType.Password) { editor.edit(password = it) }
            }
            Hint("地址以 https:// 开头，可包含端口和代理路径。密码仅用于本次登录。")
        }
    }
}

@Composable
internal fun LoginField(label: String, value: String, enabled: Boolean, type: KeyboardType, change: (String) -> Unit) {
    val password = type == KeyboardType.Password
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value, change, Modifier.fillMaxWidth(), enabled = enabled, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false,
            imeAction = if (password) ImeAction.Done else ImeAction.Next),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
    )
}

@Composable
private fun ConnectionResults(state: ConnectionState, editor: ConnectionEditor, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
        if (state.choices.size > 1) {
            SettingsGroup("选择视频库", Modifier.fillMaxWidth()) {
                for (item in state.choices) {
                    SettingsRow(item.libraryId, item.description, selected = item.libraryId == state.selected,
                        enabled = state.editable) { editor.select(item.libraryId) }
                }
            }
        }
        Surface(shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(BlitzSpacing.content).semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                Text(when {
                    state.accountId != null -> "只读身份已确认 · ID ${state.accountId}"
                    state.step == Step.LOGIN -> "正在验证 OpenList 身份…"
                    state.step == Step.SAVED -> "配置已保存到本机"
                    state.personalSite != null -> "VPS 视频库 · 可选"
                    else -> "OpenList 身份待验证"
                }, style = MaterialTheme.typography.titleMedium)
                val verified = state.verified
                Text(when {
                    verified != null -> "视频库可读 · ${verified.libraryId}\n${verified.description}"
                    state.step == Step.DISCOVER -> "正在查找已发布的视频库…"
                    state.step == Step.VERIFY -> "正在校验视频库 ${state.selected}…"
                    state.step == Step.CHOOSE && state.choices.size > 1 -> "请选择视频库进行校验"
                    state.accountId != null && state.problem != null -> "视频库未通过检查"
                    state.saved != null -> "可在首页或设置查看本机视频库状态"
                    else -> "视频库待读取"
                })
                if (verified?.fallback == true) Text("较新发布损坏，已回退到上方旧版。", color = MaterialTheme.colorScheme.error)
                Hint(state.permission ?: "播放列表读写权限未检测。")
                state.problem?.let {
                    if (state.personalSite != null && it == Problem.EMPTY) Hint("VPS 尚未发布视频库，仍可访问已授权的家庭来源。")
                    else Text(it.hint, color = MaterialTheme.colorScheme.error)
                }
                if (state.step == Step.CONFIRM) {
                    Text("确认切换到 ${state.selected}（账号 ID ${state.accountId}）？\n${state.address}\n原库的本机数据会保留。待同步的列表编辑只保留在原账号和原库中。")
                }
            }
        }
        ConnectionActions(state, editor)
    }
}

@Composable
private fun ConnectionActions(state: ConnectionState, editor: ConnectionEditor) {
    val focus = LocalFocusManager.current
    val confirm = state.step == Step.CONFIRM
    val secondary: @Composable (Modifier) -> Unit = { modifier ->
        FilledTonalButton(
            onClick = {
                focus.clearFocus()
                when {
                    confirm -> editor.cancelConfirmation()
                    state.checking -> editor.edit()
                    else -> editor.test()
                }
            },
            enabled = confirm || state.checking || state.canTest,
            modifier = modifier.heightIn(min = BlitzSpacing.touchTarget),
        ) {
            Text(when {
                confirm -> "取消"
                state.checking -> "取消测试"
                state.personalSite != null -> "查找 VPS 视频库"
                else -> "测试连接"
            })
        }
    }
    val primary: @Composable (Modifier) -> Unit = { modifier ->
        Button(
            onClick = { focus.clearFocus(); editor.save(confirm) },
            enabled = state.canSave || confirm, modifier = modifier.heightIn(min = BlitzSpacing.touchTarget),
        ) { Text(if (confirm) "确认切换" else if (state.step == Step.SAVING) "保存中…" else "保存配置") }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = BlitzSpacing.content)) {
        if (maxWidth < 272.dp * LocalDensity.current.fontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                secondary(Modifier.fillMaxWidth())
                primary(Modifier.fillMaxWidth())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                secondary(Modifier.weight(1f))
                primary(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal val Problem.hint get() = when (this) {
    Problem.REVISION -> "发布版本倒退或冲突，请稍后重试或核对网盘发布。"
    Problem.DATABASE -> "无法读写本机视频库，请检查剩余空间后重试。"
    Problem.ADDRESS -> "请输入有效的 HTTPS 站点地址，不含账号、查询参数或片段。"
    Problem.LOGIN -> "登录失败，请核对普通账号和密码。"
    Problem.ACCOUNT -> "无法确认只读身份，请使用已启用的普通只读账号。"
    Problem.EXPIRED -> "会话失效或身份已变更，请重新登录。"
    Problem.DENIED -> "没有读取权限，请检查账号的目录授权。"
    Problem.MISSING -> "找不到指定库或文件，请检查发布和挂载路径。"
    Problem.NETWORK -> "网盘暂时不可达，请检查网络后重试。"
    Problem.CERTIFICATE -> "无法验证 HTTPS 证书，请检查站点配置。"
    Problem.REDIRECT -> "站点要求重定向，请直接填写最终 HTTPS 地址。"
    Problem.RESPONSE -> "网盘响应异常，请检查服务后重试。"
    Problem.PAGING -> "目录返回不完整，请重新测试。"
    Problem.SIGNATURE -> "未取得有效的同站签名地址，请检查代理配置。"
    Problem.SIGN_EXPIRED -> "文件签名已失效，请重试。"
    Problem.EMPTY -> "尚未发现已发布的视频库，请先在 BlitzDownloader 完成备份。"
    Problem.DAMAGED -> "没有通过完整校验的版本，请检查视频库发布。"
    Problem.STORAGE -> "无法保存配置，请检查本机存储后重试。"
    Problem.UNLOCK -> "无法读取本机授权，请重新登录。"
}
