package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.blitzwatch.data.connection.shortLibraryId
import com.blitzfeng.blitzwatch.data.library.LibraryState
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsRow

@Composable
internal fun ShortSourcePicker(home: Boolean, select: (Boolean) -> Unit, nas: NasWatch, state: LibraryState) {
    var show by remember { mutableStateOf(false) }
    TextButton({ show = true }, Modifier.heightIn(min = BlitzSpacing.touchTarget)
        .semantics { contentDescription = "切换短视频来源" }) {
        Text(if (home) "家庭 NAS ▾" else "VPS ▾", maxLines = 1)
    }
    if (!show) return
    WatchSheet("短视频来源", { show = false }) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Column(Modifier.selectableGroup()) {
                SettingsRow("VPS", "读取原网盘的短视频", selected = !home) {
                    show = false
                    if (home) select(false)
                }
                SettingsRow("家庭 NAS", "读取下载器备份到家庭盘的短视频", selected = home) {
                    show = false
                    if (!home) select(true)
                }
            }
            if (home) {
                val status by nas.connection.status.collectAsStateWithLifecycle()
                SettingsRow("重新查找家庭短视频库",
                    listOfNotNull(state.scope?.shortLibraryId, status).joinToString(" · ")) {
                    show = false
                    nas.shorts.discover()
                }
            }
        }
    }
}

@Composable
internal fun ShortLibraryPrompt(car: Boolean, shorts: NasShorts, state: LibraryState, configure: () -> Unit) {
    val choices = shorts.choices
    val message = shorts.error ?: state.problem?.shortHint
    val login = state.loginRequired || state.problem == Problem.DENIED || shorts.needsLogin
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val body = Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
            .padding(horizontal = BlitzSpacing.content)
        when {
            choices.isNotEmpty() -> Column(body) {
                Text("选择家庭短视频库", style = MaterialTheme.typography.titleLarge)
                choices.forEach { id -> SettingsRow(id, "加载这个视频库") { shorts.discover(id) } }
            }
            message != null -> LibraryPrompt(car, "家庭 NAS 短视频", message,
                if (login) "配置家庭 NAS" else "重试",
                if (login) configure else ({ shorts.discover() }), body,
                alternate = configure.takeUnless { login })
            else -> Column(body) {
                val status by shorts.status.collectAsStateWithLifecycle()
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在读取家庭短视频库 · $status", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
