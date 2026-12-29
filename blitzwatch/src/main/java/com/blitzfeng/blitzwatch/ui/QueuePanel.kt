package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.connection.homeSource
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.designsystem.SettingsSwitchRow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WatchSheet(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    // 弹层使用独立窗口，沿用宿主的字号缩放。
    val scale = LocalDensity.current.fontScale
    ModalBottomSheet(
        onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        val density = androidx.compose.ui.unit.Density(LocalDensity.current.density, scale)
        CompositionLocalProvider(LocalDensity provides density) {
            Column(Modifier.fillMaxWidth().padding(horizontal = BlitzSpacing.content)
                .padding(bottom = BlitzSpacing.content)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold)
                    IconButton(close) { Icon(painterResource(R.drawable.ic_close), "关闭$title") }
                }
                content()
            }
        }
    }
}

@Composable
internal fun OrderSwitches(
    settings: WatchSettings, enabled: Boolean, shuffle: (Boolean) -> Unit, loop: (Boolean) -> Unit,
    state: WatchState,
) {
    SettingsSwitchRow("随机播放", "打乱本轮剩余作品", settings.shuffle, enabled = enabled, onCheckedChange = shuffle)
    state.Notice(Preference.SHUFFLE)
    SettingsSwitchRow("列表循环", "播完队列后开始新一轮", settings.loop, enabled = enabled, onCheckedChange = loop)
    state.Notice(Preference.LOOP)
}

@Composable
internal fun Details(
    film: Film, resolution: String?, cache: com.blitzfeng.blitzwatch.playback.PlaybackCache,
    revision: HomeRevision?, close: () -> Unit,
) {
    val status by produceState<String?>(null, film.asset, revision) {
        val scope = revision?.scope ?: return@produceState
        while (true) {
            val coverage = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                cache.coverage(com.blitzfeng.blitzwatch.playback.videoKey(scope, film.asset), film.asset.size)
            }
            value = when {
                coverage == null -> null
                coverage.complete -> "完整缓存"
                coverage.bytes == 0L -> "无缓存"
                else -> "部分缓存 · ${capacity(coverage.bytes)}"
            }
            kotlinx.coroutines.delay(1000)
        }
    }
    WatchSheet("视频详情", close) {
        Column(Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap)) {
            val published = film.publishedAtSec?.takeIf { it in 1..253402300799L }?.let {
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(it * 1000))
            }
            val size = film.asset.size.takeIf { it > 0 }?.let { String.format(Locale.ROOT, "%,d 字节", it) }
            val entries = if (revision?.scope?.homeSource == null) listOf(
                "作者" to film.author, "发布时间" to published, "标签" to film.tags.joinToString(" · "),
                "分辨率" to resolution, "文件大小" to size, "本机缓存" to status,
                "离线副本" to if (film.asset.videoId in LocalOffline.current.files) "已离线" else "未离线",
            ) else listOf("目录或合集" to film.author, "分辨率" to resolution, "文件大小" to size, "本机缓存" to status)
            for ((label, value) in entries) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value?.takeIf { it.isNotBlank() } ?: "未知", Modifier.weight(2f),
                        style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
internal fun videoCard(store: ViewingStore, revision: HomeRevision, id: String): State<Result<HomeVideo?>?> =
    key(store, revision, id) {
        produceState<Result<HomeVideo?>?>(null) {
            value = runCatching { store.card(revision.localId, id) }
        }
    }

@Composable
internal fun Thumbnail(card: HomeVideo?, revision: HomeRevision, covers: CoverLoader) {
    Thumbnail(card?.cover, revision, covers)
}

@Composable
internal fun Thumbnail(cover: Cover?, revision: HomeRevision, covers: CoverLoader) {
    val image by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, cover, revision) {
        value = cover?.let { covers.load(revision, it)?.asImageBitmap() }
    }
    Box(Modifier.size(38.dp, 50.dp).clip(MaterialTheme.shapes.small)
        .background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        val bitmap = image
        if (bitmap != null) Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(painterResource(R.drawable.ic_all), null, tint = MaterialTheme.colorScheme.secondary)
    }
}

@Composable
internal fun ItemLabel(title: String, subtitle: String, modifier: Modifier) {
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun location(source: String, index: Int, size: Int) = "$source · 第 ${index + 1} / $size 条"

@Composable
internal fun QueuePanel(
    revision: HomeRevision, store: ViewingStore, covers: CoverLoader, round: Round, index: Int,
    close: () -> Unit, jump: (String) -> Unit, save: (() -> Unit)? = null,
) {
    WatchSheet("播放队列", close) {
        Text(location(round.source, index, round.ids.size), Modifier.padding(vertical = BlitzSpacing.inline),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val list = rememberLazyListState((index - 1).coerceAtLeast(0))
        LaunchedEffect(index) {
            if (list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, false).testTag("queue-list"), state = list) {
            items(round.ids.size, key = { round.ids[it] }) { i ->
                val id = round.ids[i]
                val item by videoCard(store, revision, id)
                val card = item?.getOrNull()
                val current = i == index
                val colors = MaterialTheme.colorScheme
                Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                    .then(if (current) Modifier.background(colors.secondaryContainer) else Modifier)
                    .semantics { selected = current }.testTag("queue-$id")
                    .clickable(enabled = card != null || id in LocalOffline.current.files) { close(); jump(id) }
                    .heightIn(min = 68.dp).padding(BlitzSpacing.inline),
                    horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(36.dp), contentAlignment = Alignment.Center) {
                        if (current) Icon(painterResource(R.drawable.ic_play), "当前作品", tint = colors.secondary)
                        else Text((i + 1).toString(), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                    Thumbnail(card, revision, covers)
                    ItemLabel(card?.description?.ifBlank { "暂无描述" } ?: if (item == null) "读取中" else "作品资料不可用",
                        card?.author.orEmpty() + if (id in LocalOffline.current.files) " · 已离线" else "", Modifier.weight(1f))
                }
            }
        }
        if (save != null) TextButton(save) { Text("加入播放列表") }
    }
}

@Composable
internal fun ResumeBar(
    car: Boolean, revision: HomeRevision, store: ViewingStore, covers: CoverLoader,
    point: PlaybackPoint, session: Long, play: (String?) -> Unit,
) {
    val item by videoCard(store, revision, point.videoId)
    val card = item?.getOrNull()
    val replay = point.intent == PlayIntent.ENDED
    val action = if (replay) "重新播放" else "继续播放"
    var show by remember(point) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = BlitzSpacing.inline),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).testTag("resume").clickable { play(null) }
                .padding(vertical = BlitzSpacing.inline),
                horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_play), action, Modifier.size(if (car) 60.dp else 48.dp)
                    .background(colors.primary, CircleShape).padding(BlitzSpacing.inline), tint = colors.onPrimary)
                val largeText = LocalDensity.current.fontScale > 1.25f
                if (!largeText) Thumbnail(card, revision, covers)
                val subtitle = if (largeText) "${point.ordinal + 1}/${point.total} · ${point.source}"
                    else location(point.source, point.ordinal, point.total)
                ItemLabel("$action · " + (card?.description ?: if (item == null) "读取中" else "作品已失效"),
                    subtitle, Modifier.weight(1f))
            }
            Column(Modifier.widthIn(min = BlitzSpacing.touchTarget).clickable { show = true }
                .heightIn(min = BlitzSpacing.touchTarget), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                Icon(painterResource(R.drawable.ic_playlist), null)
                Text("列表", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    if (show) {
        val result by produceState<Result<Round?>?>(null, point) { value = runCatching { store.restore(point, session) } }
        val round = result?.getOrNull()
        if (round != null) QueuePanel(revision, store, covers, round, point.ordinal, { show = false }, play)
        else if (result != null) WatchSheet("播放队列", { show = false }) { Text("队列已失效，请重新点播") }
    }
}
