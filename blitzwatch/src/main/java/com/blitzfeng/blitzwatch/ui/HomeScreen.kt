package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.library.LibraryState
import com.blitzfeng.core.designsystem.BlitzSpacing

private enum class Destination(val title: String, val icon: Int) {
    All("全部", R.drawable.ic_all),
    Playlists("播放列表", R.drawable.ic_playlist),
    Offline("已离线", R.drawable.ic_offline),
    Authors("作者", R.drawable.ic_author),
    Tags("标签", R.drawable.ic_tag),
    Search("搜索", R.drawable.ic_search),
    Settings("设置", R.drawable.ic_settings),
}

@Composable
internal fun HomeScreen(
    car: Boolean,
    cloud: ConnectionState = ConnectionState(Step.IDLE),
    onConfigure: () -> Unit = {},
    library: LibraryState = LibraryState(),
    refresh: () -> Unit = {},
    onSettings: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(
                start = if (car) BlitzSpacing.section else BlitzSpacing.content,
                end = BlitzSpacing.inline, top = BlitzSpacing.inline, bottom = BlitzSpacing.inline,
            ).heightIn(min = if (car) 56.dp else BlitzSpacing.touchTarget),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
        ) {
            Image(painterResource(R.drawable.watch_logo), null, Modifier.size(if (car) 42.dp else 32.dp))
            Text(
                stringResource(R.string.app_name), Modifier.weight(1f),
                style = if (car) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            if (!car) {
                IconButton(onClick = onSettings, modifier = Modifier.size(BlitzSpacing.touchTarget)) {
                    Icon(painterResource(R.drawable.ic_settings), "设置", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (car) {
            Row(Modifier.fillMaxSize()) {
                CarRail(onSettings)
                LibraryContent(car, cloud, onConfigure, library, refresh)
            }
        } else {
            Box(Modifier.weight(1f)) { LibraryContent(car, cloud, onConfigure, library, refresh) }
            Row(Modifier.fillMaxWidth().padding(vertical = BlitzSpacing.inline)) {
                listOf(
                    Destination.All, Destination.Authors, Destination.Tags,
                    Destination.Playlists, Destination.Offline,
                ).forEach { item ->
                    NavigationItem(item, false, 64.dp, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun CarRail(onSettings: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxHeight()) {
        val width = if (maxWidth >= 600.dp) 104.dp else 80.dp
        val height = ((maxHeight - 24.dp) / 7).coerceIn(64.dp, 104.dp)
        Column(Modifier.width(width).fillMaxHeight()) {
            BoxWithConstraints(Modifier.weight(1f)) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        NavigationItem(Destination.All, true, height)
                        NavigationItem(Destination.Playlists, true, height)
                        NavigationItem(Destination.Offline, true, height)
                    }
                    HorizontalDivider(Modifier.width(44.dp).padding(vertical = BlitzSpacing.inline))
                    Column {
                        NavigationItem(Destination.Authors, true, height)
                        NavigationItem(Destination.Tags, true, height)
                        NavigationItem(Destination.Search, true, height)
                    }
                }
            }
            NavigationItem(Destination.Settings, true, height, onClick = onSettings)
        }
    }
}

@Composable
private fun NavigationItem(
    item: Destination,
    car: Boolean,
    minHeight: Dp,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val active = item == Destination.All
    val colors = MaterialTheme.colorScheme
    val action = if (onClick != null) {
        Modifier.clickable(role = Role.Button, onClick = onClick)
    } else {
        Modifier.semantics(mergeDescendants = true) {
            role = Role.Tab
            selected = active
            if (!active) disabled()
        }
    }
    val tint = when {
        active -> colors.secondary
        onClick != null -> colors.onSurfaceVariant
        else -> colors.onSurfaceVariant.copy(alpha = 0.68f)
    }
    Column(
        modifier.fillMaxWidth().heightIn(min = minHeight).then(action),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier.size(if (car) 68.dp else 52.dp, if (car) 40.dp else 32.dp)
                .then(if (active) Modifier.background(colors.secondaryContainer, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(item.icon), null, Modifier.size(if (car) 28.dp else 24.dp), tint)
        }
        Text(
            item.title, color = tint, textAlign = TextAlign.Center,
            style = if (car) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelMedium,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun LibraryContent(
    car: Boolean, cloud: ConnectionState, onConfigure: () -> Unit, library: LibraryState, refresh: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val showSortLabel = maxWidth >= 300.dp * LocalDensity.current.fontScale
        val emptyHeight = (maxHeight - BlitzSpacing.touchTarget).coerceAtLeast(0.dp)
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                .padding(start = BlitzSpacing.content, end = BlitzSpacing.inline),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = BlitzSpacing.touchTarget),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "短视频", Modifier.weight(1f).semantics { heading() },
                    style = if (car) MaterialTheme.typography.headlineLarge else MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Row(
                    Modifier.semantics(mergeDescendants = true) {
                        role = Role.Button
                        disabled()
                    }
                        .padding(horizontal = BlitzSpacing.inline).alpha(0.6f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
                ) {
                    Icon(painterResource(R.drawable.ic_sort), "排序", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (showSortLabel) {
                        Text("最近下载", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (!car) {
                    Box(
                        Modifier.size(BlitzSpacing.touchTarget).semantics(mergeDescendants = true) {
                            role = Role.Button
                            disabled()
                        },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_search), "搜索",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        )
                    }
                }
            }
            LibraryStatus(car, cloud, onConfigure, library, refresh, Modifier.heightIn(min = emptyHeight))
        }
    }
}

@Composable
private fun LibraryStatus(
    car: Boolean, cloud: ConnectionState, onConfigure: () -> Unit,
    library: LibraryState, refresh: () -> Unit, modifier: Modifier,
) {
    Column(
        modifier.fillMaxWidth().padding(end = BlitzSpacing.inline, top = BlitzSpacing.section, bottom = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LibraryIllustration(Modifier.width(if (car) 216.dp else 176.dp))
        Text(
            cloud.summary, Modifier.padding(top = BlitzSpacing.content), textAlign = TextAlign.Center,
            style = if (car) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
        Text(
            if (cloud.saved == null) "使用 OpenList 只读账号连接视频库。"
            else library.description,
            Modifier.padding(top = BlitzSpacing.inline),
            textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = if (car) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium,
        )
        Button(
            onClick = if (cloud.saved == null) onConfigure else refresh,
            enabled = cloud.step != Step.RESTORE && !library.busy,
            modifier = Modifier.padding(top = BlitzSpacing.section).heightIn(min = BlitzSpacing.touchTarget),
        ) {
            Text(if (cloud.saved == null) "网盘配置" else library.action, style = MaterialTheme.typography.titleMedium)
        }
        if (cloud.saved != null) {
            TextButton(onClick = onConfigure, modifier = Modifier.heightIn(min = BlitzSpacing.touchTarget)) {
                Text("网盘配置")
            }
        }
    }
}

@Preview(widthDp = 360, heightDp = 800)
@Composable
private fun PhoneDay() {
    WatchTheme(false) { Surface(color = MaterialTheme.colorScheme.background) { HomeScreen(false) {} } }
}

@Preview(widthDp = 720, heightDp = 1100)
@Composable
private fun CarNight() {
    WatchTheme(true) { Surface(color = MaterialTheme.colorScheme.background) { HomeScreen(true) {} } }
}
