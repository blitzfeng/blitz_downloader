package com.blitz.downloader.activity

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.blitz.downloader.data.SampleCursor
import com.blitz.downloader.data.SampleFilter
import com.blitz.downloader.data.SamplePage
import com.blitz.downloader.data.SampleRules
import com.blitz.downloader.data.ThresholdVideo
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.dialog.RoundedDialogTitle
import com.blitz.downloader.model.PreferenceJson
import com.blitz.downloader.model.filter.TagQuery
import com.blitz.downloader.model.filter.TagQueryOp
import com.blitz.downloader.model.filter.TagQueryRule
import com.blitz.downloader.util.TagQueryFormatter
import com.blitz.downloader.viewmodel.TagThresholdViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
internal fun SamplePicker(
    model: TagThresholdViewModel, scope: SampleFilter, label: String,
    reference: ThresholdVideo?, referenceLabel: String, card: @Composable (ThresholdVideo) -> Unit,
) {
    var keyword by rememberSaveable { mutableStateOf("") }
    var encoded by rememberSaveable { mutableStateOf("") }
    var sameOnly by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    val rules = remember(encoded) { PreferenceJson.decode<SampleRules>(encoded) ?: SampleRules() }
    val target = reference?.otherTagNames.orEmpty()
    val filter = scope.copy(keyword = keyword.trim(), rules = rules, sameTags = if (sameOnly) target else emptyList())
    // 返回上一页只需要每页起点，不缓存旧页的视频列表。
    var starts by rememberSaveable(filter) { mutableStateOf(longArrayOf()) }
    val number = starts.size / 2 + 1
    val focus = LocalFocusManager.current
    if (editing) {
        SampleRuleDialog(model, rules, dismiss = { editing = false }) {
            encoded = PreferenceJson.encode(it)
            editing = false
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        OutlinedTextField(keyword, { keyword = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text("搜索文案、标签或视频 ID") }, singleLine = true,
            trailingIcon = if (keyword.isEmpty()) null else {
                { TextButton(onClick = { keyword = "" }) { Text("清空") } }
            })
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = rules.query.isActive, onClick = { focus.clearFocus(); editing = true },
                label = { Text("标签筛选") })
            if (target.isNotEmpty()) {
                FilterChip(selected = sameOnly, onClick = { sameOnly = !sameOnly; focus.clearFocus() },
                    label = { Text("只看相同标签（忽略夯）") })
            }
            if (rules.query.isActive || sameOnly || keyword.isNotEmpty()) {
                TextButton(onClick = { encoded = ""; sameOnly = false; keyword = ""; focus.clearFocus() }) { Text("重置") }
            }
        }
        if (rules.query.isActive) {
            Text(ruleSummary(rules), Modifier.fillMaxWidth().clickable { editing = true },
                maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        }
        key(filter, number) {
            var retry by remember { mutableIntStateOf(0) }
            var page by remember { mutableStateOf<SamplePage?>(null) }
            var failed by remember { mutableStateOf(false) }
            LaunchedEffect(retry) {
                failed = false
                if (keyword.isNotBlank() && number == 1) delay(220)
                val after = if (starts.isEmpty()) null else SampleCursor(starts[starts.size - 2], starts.last())
                try {
                    page = model.samplePage(filter, after)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed = true
                }
            }
            val result = page
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("$label · 第 ${number} 页", style = MaterialTheme.typography.bodySmall)
                    if (reference != null) {
                        Text("已选$referenceLabel · " + reference.tagNames.joinToString(" · ").ifEmpty { "未打标签" },
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                when {
                    failed -> item { TextButton(onClick = { retry++ }) { Text("读取失败，点击重试") } }
                    result == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    result.items.isEmpty() -> item { Text("没有符合条件的本地视频") }
                    else -> items(result.items, key = { it.id }) { card(it) }
                }
                if (result != null && (number > 1 || result.next != null)) item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(enabled = number > 1, onClick = {
                            focus.clearFocus()
                            starts = starts.copyOf(starts.size - 2)
                        }) { Text("上一页") }
                        Text("第 ${number} 页", style = MaterialTheme.typography.labelLarge)
                        Button(enabled = result.next != null, onClick = {
                            focus.clearFocus()
                            result.next?.let { starts += longArrayOf(it.created, it.row) }
                        }) { Text("下一页") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ruleSummary(rules: SampleRules): String =
    TagQueryFormatter.format(LocalContext.current, rules.query) +
        if (rules.excludeChildren) " · 排除「${rules.query.base}」的全部子标签" else ""

@Composable
private fun SampleRuleDialog(
    model: TagThresholdViewModel, initial: SampleRules, dismiss: () -> Unit, apply: (SampleRules) -> Unit,
) {
    var encoded by rememberSaveable { mutableStateOf(PreferenceJson.encode(initial)) }
    val draft = remember(encoded) { PreferenceJson.decode<SampleRules>(encoded) ?: SampleRules() }
    val query = draft.query
    val focus = LocalFocusManager.current
    var op by rememberSaveable { mutableStateOf(TagQueryOp.AND) }
    var search by rememberSaveable { mutableStateOf("") }
    var tags by remember { mutableStateOf<List<TagEntity>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            tags = model.sampleTags()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val visible = remember(tags, search) {
        tags.orEmpty().filter { it.tagName.contains(search.trim(), ignoreCase = true) }
    }
    val hasChildren = query.isActive && tags.orEmpty().any { it.parentTagName == query.base }
    fun edit(value: SampleRules) { encoded = PreferenceJson.encode(value) }
    AlertDialog(onDismissRequest = dismiss, title = { RoundedDialogTitle("标签筛选") },
        text = {
            Column {
                if (query.isActive) {
                    Text(ruleSummary(draft), Modifier.horizontalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.titleSmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = {
                            edit(if (query.rules.isEmpty()) SampleRules() else
                                draft.copy(query = query.copy(rules = query.rules.dropLast(1))))
                        }) { Text("撤销上一步") }
                        TextButton(onClick = { edit(SampleRules()); search = "" }) { Text("清除条件") }
                    }
                    if (hasChildren) {
                        FilterChip(draft.excludeChildren, { edit(draft.copy(excludeChildren = !draft.excludeChildren)) },
                            label = { Text("排除全部子标签") })
                    }
                    Text("先选运算，再点标签。按添加顺序计算。", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((operation, title) in listOf(TagQueryOp.AND to "与", TagQueryOp.OR to "或", TagQueryOp.NOT to "非")) {
                            FilterChip(op == operation, { op = operation }, label = { Text(title) })
                        }
                    }
                } else {
                    Text("先选一个已有标签，再用与、或、非组合筛选。")
                }
                OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("查找标签") })
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    when {
                        failed -> item { Text("读取失败，请重新打开筛选") }
                        tags == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                        visible.isEmpty() -> item { Text("没有匹配的标签") }
                    }
                    items(visible, key = { it.tagName }) { tag ->
                        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                            val next = if (!query.isActive) TagQuery(tag.tagName) else
                                query.copy(rules = query.rules + TagQueryRule(op, tag.tagName))
                            focus.clearFocus()
                            edit(draft.copy(query = next))
                            search = ""
                        }.padding(vertical = 8.dp), verticalArrangement = Arrangement.Center) {
                            Text(tag.tagName, style = MaterialTheme.typography.bodyLarge)
                            if (tag.parentTagName.isNotEmpty()) Text("上级 · ${tag.parentTagName}",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { apply(draft) }) { Text("应用") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}
