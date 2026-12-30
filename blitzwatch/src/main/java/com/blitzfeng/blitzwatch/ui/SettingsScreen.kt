package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import com.blitzfeng.blitzwatch.data.PlayCount
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.Appearance
import com.blitzfeng.blitzwatch.data.LayoutMode
import com.blitzfeng.blitzwatch.data.connection.personalShorts
import com.blitzfeng.blitzwatch.data.library.LibraryState
import com.blitzfeng.blitzwatch.data.library.MediaLibraryRepository
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsRow
import com.blitzfeng.core.designsystem.SettingsSwitchRow

@Composable
internal fun SettingsScreen(
    state: WatchState,
    display: DisplayMode,
    onLayout: (LayoutMode) -> Unit,
    onAppearance: (Appearance) -> Unit,
    retryRead: () -> Unit,
    portrait: Boolean,
    onPortrait: (Boolean) -> Unit,
    onSteering: (Boolean) -> Unit,
    cloud: ConnectionState,
    onConfigure: () -> Unit,
    library: LibraryState,
    media: MediaLibraryRepository,
    onCheckOnStart: (Boolean) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    titleModifier: Modifier = Modifier,
    onCount: (PlayCount) -> Unit,
    onAutoHide: (Boolean) -> Unit,
    onResumePlayback: (Boolean) -> Unit,
    onShuffle: (Boolean) -> Unit,
    onLoop: (Boolean) -> Unit,
    onAutoResume: (Boolean) -> Unit,
    history: () -> Unit,
    storage: () -> Unit,
    sync: () -> Unit = {},
    nas: () -> Unit = {},
    personal: () -> Unit = {},
) {
    val settings = state.settings ?: return
    val summary = rememberSettingsSync(media, library)
    val showSync = if (settings.homeShorts) library.scope?.personalShorts == true else cloud.saved != null
    val scroll = rememberScrollState()
    LaunchedEffect(state.readFailed) { if (state.readFailed) scroll.scrollTo(0) }
    val gap = BlitzSpacing.content
    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.widthIn(max = 960.dp).fillMaxWidth().padding(BlitzSpacing.inline),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(BlitzSpacing.touchTarget)) {
                Icon(painterResource(R.drawable.ic_back), contentDescription = "返回首页")
            }
            Box(
                titleModifier.sizeIn(BlitzSpacing.touchTarget, BlitzSpacing.touchTarget)
                    .semantics(mergeDescendants = true) { heading() },
                contentAlignment = Alignment.CenterStart,
            ) {
                Text("设置", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
        }

        Column(
            Modifier.widthIn(max = if (display.car) 960.dp else 560.dp)
                .fillMaxWidth().weight(1f).verticalScroll(scroll)
                .padding(start = gap, end = gap, bottom = BlitzSpacing.section),
            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.section),
        ) {
            if (state.readFailed) {
                Text(state.readError, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = retryRead, modifier = Modifier.sizeIn(minHeight = BlitzSpacing.touchTarget)) { Text("重新读取") }
            }
            SettingsGroup("当前视频库", Modifier, singleChoice = false) {
                SettingsRow("个人账号", cloud.personalSummary, enabled = cloud.step != Step.RESTORE, onClick = personal)
                SettingsRow("网盘配置", if (settings.homeShorts) "VPS · ${cloud.summary}" else cloud.savedSummary(library),
                    enabled = cloud.step != Step.RESTORE, onClick = onConfigure)
                SettingsRow("家庭 NAS", if (cloud.personalSite != null) "个人账号 · 媒体只读，列表按授权同步"
                    else if (settings.homeShorts) "当前短视频来源 · 手动配置的列表仅保存在本机"
                    else "网盘配置 · 只读账号与家庭组网", onClick = nas)
                if (showSync) {
                    SettingsRow("数据同步", summary.summary, onClick = sync)
                    if (summary.needsLogin || summary.isolated) {
                        SettingsRow(if (summary.isolated) "核对网盘配置" else "重新登录",
                            "核对当前账号与视频库", onClick = if (settings.homeShorts) personal else onConfigure)
                    }
                }
                SettingsSwitchRow("启动时检查视频库", "仅控制资料更新，关闭后仍可手动同步。列表自动同步不受影响。",
                    settings.checkOnStart, enabled = !state.readFailed, onCheckedChange = onCheckOnStart)
                state.Notice(Preference.CHECK)
            }
            val layouts: @Composable (Modifier) -> Unit = { modifier ->
                SettingsGroup("布局模式", modifier) {
                    for (mode in LayoutMode.entries) {
                        val (title, summary) = when (mode) {
                            LayoutMode.AUTO -> "自动" to "根据窗口大小选择布局"
                            LayoutMode.CAR -> "车机" to "导航放在左侧"
                            LayoutMode.PHONE -> "手机" to "导航放在底部"
                        }
                        SettingsRow(title, summary, enabled = !state.readFailed, selected = settings.layout == mode) {
                            onLayout(mode)
                        }
                    }
                    state.Notice(Preference.LAYOUT)
                }
            }
            val appearances: @Composable (Modifier) -> Unit = { modifier ->
                SettingsGroup("外观模式", modifier) {
                    for (mode in Appearance.entries) {
                        val (title, summary) = when (mode) {
                            Appearance.SYSTEM -> "跟随系统" to "随系统切换深浅色"
                            Appearance.DARK -> "深色" to "始终使用深色背景"
                            Appearance.LIGHT -> "浅色" to "始终使用浅色背景"
                        }
                        SettingsRow(title, summary, enabled = !state.readFailed, selected = settings.appearance == mode) {
                            onAppearance(mode)
                        }
                    }
                    state.Notice(Preference.THEME)
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (display.car && maxWidth >= 568.dp) {
                    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                        layouts(Modifier.weight(1f))
                        appearances(Modifier.weight(1f))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(BlitzSpacing.section)) {
                        layouts(Modifier)
                        appearances(Modifier)
                    }
                }
            }
            SettingsGroup("播放", Modifier, singleChoice = false) {
                var edit by rememberSaveable { mutableStateOf(false) }
                SettingsRow("每条播放次数", settings.playCount.label, enabled = !state.readFailed) { edit = true }
                state.Notice(Preference.COUNT)
                OrderSwitches(settings, !state.readFailed, onShuffle, onLoop, state)
                SettingsSwitchRow("启动自动续播", "启动时接续上次播放，手动暂停的作品仍暂停",
                    settings.autoResume, enabled = !state.readFailed, onCheckedChange = onAutoResume)
                state.Notice(Preference.AUTO_RESUME)
                SettingsSwitchRow("返回前台恢复播放", "仅恢复离开前正在播放的视频",
                    settings.resumePlayback, enabled = !state.readFailed, onCheckedChange = onResumePlayback)
                state.Notice(Preference.RESUME)
                SettingsSwitchRow("自动隐藏播放控件", "播放中 5 秒无操作后隐藏，轻触画面可再次显示",
                    settings.autoHide, enabled = !state.readFailed, onCheckedChange = onAutoHide)
                state.Notice(Preference.HIDE)
                if (edit && state.writable) PlayCountSheet(settings.playCount, onCount) { edit = false }
                SettingsRow("播放历史", "查看或清除本机当前库的记录",
                    enabled = library.revision != null && !library.loginRequired, onClick = history)
            }
            Surface(shape = MaterialTheme.shapes.medium) {
                SettingsRow("离线与缓存", "空间管理 · 播放缓存上限 ${settings.cacheLimit.label}", onClick = storage)
            }
            SettingsGroup("车机控制", Modifier, singleChoice = false) {
                SettingsSwitchRow(
                    "启动竖屏", "向系统请求竖屏，关闭后跟随系统",
                    portrait, enabled = !state.readFailed, onCheckedChange = onPortrait,
                )
                state.Notice(Preference.PORTRAIT)
                SettingsSwitchRow(
                    "方向盘切换", "允许在播放页用媒体键切换上一条和下一条",
                    settings.steeringEnabled, enabled = !state.readFailed, onCheckedChange = onSteering,
                )
                state.Notice(Preference.STEERING)
            }
            val layout = if (display.car) "车机" else "手机"
            val color = if (display.dark) "深色" else "浅色"
            Text(
                "当前为${layout}布局 · $color。设置仅保存在本机。",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        SyncButton(display.car, media, summary)
    }
}

@Composable
internal fun SettingsGroup(
    title: String,
    modifier: Modifier,
    singleChoice: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
        Text(
            title, color = MaterialTheme.colorScheme.secondary,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        Surface(shape = MaterialTheme.shapes.medium) {
            Column(if (singleChoice) Modifier.selectableGroup() else Modifier, content = content)
        }
    }
}


@Composable
internal fun WatchState.Notice(item: Preference) {
    notice(item)?.let {
        Text(it, Modifier.padding(horizontal = BlitzSpacing.content, vertical = BlitzSpacing.inline),
            color = if (item in failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
    }
}
