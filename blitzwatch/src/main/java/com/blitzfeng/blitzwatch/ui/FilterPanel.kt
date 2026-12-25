package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilterPanel(
    car: Boolean, filters: HomeFilters, panel: Panel,
    repository: MediaLibraryRepository, revision: HomeRevision,
    authors: Result<List<Candidate>>?, tags: Result<List<Candidate>>?,
) {
    val close = { filters.open(null) }
    val content: @Composable () -> Unit = {
        key(panel) {
            val q = if (car) filters.applied else filters.draft
            val edit: (VideoQuery) -> Unit = { filters.edit(it, car) }
            val count = if (!car && panel != Panel.AUTHORS) preview(repository, revision, q) else null
            val data = when (panel) {
                Panel.AUTHORS -> authors
                Panel.TAGS -> tags
                Panel.SEARCH -> null
            }
            val rows = data?.getOrNull().orEmpty()
            val input = filters.input
            val options = remember(rows, input, panel) {
                rows.filter { it.name.contains(input.trim(), ignoreCase = true) }
            }
            val suggestions = if (panel == Panel.SEARCH) {
                suggestions(repository, revision, q)
            } else emptyList()
            val focus = LocalFocusManager.current
            Column(
                Modifier.fillMaxWidth().padding(horizontal = if (car) 12.dp else 16.dp)
                    .padding(bottom = 12.dp).testTag("filter-panel"),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (panel == Panel.SEARCH && !car) "搜索短视频" else panel.title,
                        Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    IconButton(onClick = close, modifier = Modifier.size(48.dp)) {
                        Icon(painterResource(if (car) R.drawable.ic_collapse else R.drawable.ic_close),
                            if (car) "收起" else "关闭")
                    }
                }
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f, fill = car).testTag("filter-options"),
                    verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
                    contentPadding = PaddingValues(vertical = BlitzSpacing.cardGap),
                ) {
                    item { FilterInput(panel, input) { filters.type(it, car) } }
                    if (data?.isFailure == true) item { Text("读取候选失败，请重新打开") }
                    when (panel) {
                        Panel.AUTHORS -> {
                            item {
                                AuthorRow(null, rows.sumOf { it.count }, q.author == null) {
                                    focus.clearFocus()
                                    filters.apply(q.copy(author = null), close = !car)
                                }
                            }
                            items(options, key = { it.key }) { author ->
                                AuthorRow(author, author.count, q.author == author.key) {
                                    focus.clearFocus()
                                    filters.apply(q.copy(author = author.key), close = !car)
                                }
                            }
                        }
                        Panel.TAGS -> {
                            items(options.chunked(12)) { group ->
                                Options {
                                    group.forEach { tag ->
                                        FilterChoice(tag.name, tag.key in q.tags) { edit(q.toggle(tag.key)) }
                                    }
                                }
                            }
                            item {
                                Options("多标签匹配") {
                                    FilterChoice("同时满足", !q.anyTag) { edit(q.copy(anyTag = false)) }
                                    FilterChoice("满足任一", q.anyTag) { edit(q.copy(anyTag = true)) }
                                }
                            }
                            item {
                                Options("网盘标记") {
                                    FilterChoice("我的点赞", q.liked) { edit(q.copy(liked = !q.liked)) }
                                    FilterChoice("我的收藏", q.collected) { edit(q.copy(collected = !q.collected)) }
                                }
                            }
                            item {
                                Options("本机观看状态") {
                                    Watched.entries.forEach {
                                        FilterChoice(it.title, q.watched == it) { edit(q.copy(watched = it)) }
                                    }
                                }
                            }
                        }
                        Panel.SEARCH -> {
                            if (suggestions.isNotEmpty()) item {
                                Options("快捷搜索") {
                                    suggestions.forEach { word ->
                                        FilterChoice(word, word == q.keyword) { filters.type(word, car) }
                                    }
                                }
                            }
                            item {
                                TextButton(onClick = { filters.open(Panel.AUTHORS) }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Icon(painterResource(R.drawable.ic_author), null)
                                    Text("按作者查找", Modifier.padding(start = BlitzSpacing.inline))
                                }
                            }
                        }
                    }
                    if (data?.isSuccess == true && options.isEmpty() && panel != Panel.SEARCH) {
                        item { Text("没有匹配的候选", style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                if (panel != Panel.AUTHORS) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
                        FilledTonalButton(
                            onClick = {
                                if (panel == Panel.TAGS) edit(q.without(Facet.TAG)) else filters.type("", car)
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                            ),
                        ) { Text(if (panel == Panel.TAGS) "清空标签" else "清空搜索") }
                        if (!car) {
                            Button(
                                onClick = {
                                    if (filters.draft == q && repository.state.value.revision == revision) filters.apply(q)
                                },
                                enabled = count?.isSuccess == true,
                                modifier = Modifier.weight(1.8f).heightIn(min = 52.dp),
                            ) {
                                Text(when {
                                    count == null -> "计算中…"
                                    count.isFailure -> "读取失败"
                                    else -> "查看 ${count.getOrThrow()} 条"
                                }, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
    if (car) {
        Surface(
            modifier = Modifier.fillMaxSize().padding(bottom = 12.dp),
            shape = MaterialTheme.shapes.extraLarge, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            content = content,
        )
    } else {
        ModalBottomSheet(
            onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) { content() }
    }
}

@Composable
private fun FilterInput(panel: Panel, text: String, change: (String) -> Unit) {
    val label = when (panel) {
        Panel.AUTHORS -> "搜索作者"
        Panel.TAGS -> "搜索标签"
        Panel.SEARCH -> "搜索作品或作者"
    }
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    OutlinedTextField(
        text, change, Modifier.fillMaxWidth().testTag("filter-input").semantics { contentDescription = label },
        placeholder = { Text(label, style = MaterialTheme.typography.bodyMedium) },
        leadingIcon = { Icon(painterResource(R.drawable.ic_search), null, Modifier.size(20.dp)) },
        trailingIcon = if (text.isEmpty()) null else {
            { IconButton(onClick = { change("") }) { Icon(painterResource(R.drawable.ic_close), "清除输入") } }
        },
        singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = colors.background, unfocusedContainerColor = colors.background,
            unfocusedBorderColor = colors.outlineVariant,
        ),
    )
}

@Composable
private fun Options(title: String? = null, content: @Composable FlowRowScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
        if (title != null) Text(title, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
            verticalArrangement = Arrangement.spacedBy(BlitzSpacing.inline),
            content = content,
        )
    }
}

@Composable
private fun AuthorRow(author: Candidate?, count: Int, chosen: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp).semantics { selected = chosen },
        color = if (chosen) colors.secondaryContainer else colors.surface,
        contentColor = if (chosen) colors.onSecondaryContainer else colors.onSurface,
        shape = MaterialTheme.shapes.large,
    ) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.inline)) {
            Box(Modifier.size(32.dp).background(colors.background, CircleShape), contentAlignment = Alignment.Center) {
                if (author == null) Icon(painterResource(R.drawable.ic_author), null)
                else Text(author.name.substring(0, author.name.offsetByCodePoints(0, 1)), style = MaterialTheme.typography.labelLarge, color = colors.secondary)
            }
            Text(author?.name ?: "全部作者", Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal)
            if (chosen && author != null) Icon(painterResource(R.drawable.ic_check), null)
            else Text(count.toString(), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}
