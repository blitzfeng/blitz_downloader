package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing

private val VideoOrder.title get() = when (this) {
    VideoOrder.DOWNLOADED -> "最近下载"
    VideoOrder.PUBLISHED -> "最近发布"
    VideoOrder.LIKES -> "点赞最多"
}

internal val Watched.title get() = when (this) {
    Watched.ANY -> "不限"
    Watched.SEEN -> "已看"
    Watched.UNSEEN -> "未看"
}

@Composable
internal fun OrderMenu(order: VideoOrder, enabled: Boolean, label: Boolean, select: (VideoOrder) -> Unit,
    manual: Boolean? = null, reset: () -> Unit = {}) {
    val title = if (manual == true) "列表顺序" else order.title
    var expanded by remember(enabled) { mutableStateOf(false) }
    Box {
        Row(
            Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .clickable(enabled = enabled, role = Role.Button) { expanded = true }
                .semantics { stateDescription = title },
            horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_sort), "排序", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            if (label) Text(title, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded, { expanded = false }, shape = MaterialTheme.shapes.extraSmall,
            containerColor = MaterialTheme.colorScheme.surfaceContainer) {
            if (manual != null) DropdownMenuItem({ Text("列表顺序") }, { expanded = false; reset() })
            VideoOrder.entries.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice.title) },
                    onClick = { expanded = false; select(choice) },
                    modifier = Modifier.semantics { selected = manual != true && order == choice },
                    trailingIcon = { if (manual != true && choice == order) Icon(painterResource(R.drawable.ic_check), null) },
                )
            }
        }
    }
}

@Composable
internal fun FilterChoice(
    label: String, chosen: Boolean = false, remove: Boolean = false, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick, shape = MaterialTheme.shapes.medium,
        color = if (chosen) colors.secondaryContainer else colors.surfaceContainer,
        contentColor = if (chosen) colors.onSecondaryContainer else colors.onSurface,
        modifier = Modifier.widthIn(min = 48.dp, max = 220.dp).heightIn(min = 48.dp).semantics {
            if (remove) contentDescription = "移除$label" else selected = chosen
        },
    ) {
        Row(
            Modifier.padding(horizontal = BlitzSpacing.cardGap, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (chosen && !remove) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(18.dp))
            Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (remove) Icon(painterResource(R.drawable.ic_close), null, Modifier.size(18.dp))
        }
    }
}

@Composable
internal fun Conditions(state: HomeFilters, authors: List<Candidate>, tags: List<Candidate>) {
    val q = state.applied
    val actions = remember(q, authors, tags) {
        val names = tags.associate { it.key to it.name }
        buildList<Pair<String, () -> VideoQuery>> {
            q.author?.let { key ->
                add((authors.find { it.key == key }?.name ?: "作者 · $key") to { q.copy(author = null) })
            }
            q.tags.forEach { key -> add((names[key] ?: "标签 · $key") to { q.toggle(key) }) }
            if (q.keyword.isNotEmpty()) add(q.keyword to { q.copy(keyword = "") })
            if (q.liked) add("我的点赞" to { q.copy(liked = false) })
            if (q.collected) add("我的收藏" to { q.copy(collected = false) })
            if (q.watched != Watched.ANY) add(q.watched.title to { q.copy(watched = Watched.ANY) })
        }
    }
    if (actions.isEmpty()) return
    LazyRow(
        Modifier.fillMaxWidth().padding(bottom = BlitzSpacing.inline).testTag("conditions"),
        horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
    ) {
        items(actions) { (label, next) ->
            FilterChoice(label, chosen = true, remove = true) { state.apply(next(), close = false) }
        }
    }
}

@Composable
internal fun NoMatches(clear: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(BlitzSpacing.content, Alignment.CenterVertically),
    ) {
        Text("没有匹配的短视频", style = MaterialTheme.typography.titleMedium)
        Button(onClick = clear, modifier = Modifier.heightIn(min = 48.dp)) { Text("清空条件") }
    }
}
