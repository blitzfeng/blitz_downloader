package com.blitzfeng.blitzwatch.ui

import android.os.Bundle
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import com.blitzfeng.blitzwatch.data.library.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal enum class Panel(val title: String) { AUTHORS("作者"), TAGS("标签与筛选"), SEARCH("搜索") }

// 只保存稳定键和输入，不把候选、计数、卡片或版本快照带过重建。
internal class HomeFilters {
    var offline by mutableStateOf(false)
    var lists by mutableStateOf(false)
    var listOrder by mutableIntStateOf(0)
    var applied by mutableStateOf(VideoQuery())
        private set
    var draft by mutableStateOf(VideoQuery())
        private set
    var panel by mutableStateOf<Panel?>(null)
        private set
    var input by mutableStateOf("")
        private set

    fun open(value: Panel?) {
        offline = false
        lists = false
        panel = if (panel == value) null else value
        draft = applied
        input = if (panel == Panel.SEARCH) applied.keyword else ""
    }

    fun type(value: String, car: Boolean) {
        input = value
        if (panel == Panel.SEARCH) edit(applied.copy(keyword = value.trim()), car)
    }

    fun edit(value: VideoQuery, car: Boolean) {
        draft = value
        if (car) applied = value
    }

    fun apply(value: VideoQuery = draft, close: Boolean = true) {
        applied = value
        draft = value
        if (close) open(null)
        else if (panel == Panel.SEARCH) input = value.keyword
    }

    companion object {
        private fun VideoQuery.bundle() = Bundle().apply {
            putString("playlist", playlist)
            putBoolean("manual", manual)
            putString("order", order.name)
            putString("author", author)
            putStringArrayList("tags", ArrayList(tags))
            putBoolean("any", anyTag)
            putString("keyword", keyword)
            putBoolean("liked", liked)
            putBoolean("collected", collected)
            putString("watched", watched.name)
        }

        private fun Bundle.query() = VideoQuery(
            getString("author"), TagKeys(getStringArrayList("tags").orEmpty()), getBoolean("any"),
            getString("keyword").orEmpty(), getBoolean("liked"), getBoolean("collected"),
            Watched.valueOf(requireNotNull(getString("watched"))),
            VideoOrder.valueOf(requireNotNull(getString("order"))), getString("playlist"), getBoolean("manual"),
        )

        fun saver(libraryId: String?, session: Long) = Saver<HomeFilters, Bundle>(
            save = { state ->
                Bundle().apply {
                    putString("library", libraryId)
                    putLong("session", session)
                    putBundle("applied", state.applied.bundle())
                    putBundle("draft", state.draft.bundle())
                    putBoolean("offline", state.offline)
                    putBoolean("lists", state.lists)
                    putInt("listOrder", state.listOrder)
                    putString("panel", state.panel?.name)
                    putString("input", state.input)
                }
            },
            restore = { bundle ->
                if (bundle.getString("library") != libraryId || bundle.getLong("session") != session) null
                else HomeFilters().also {
                    it.offline = bundle.getBoolean("offline")
                    it.lists = bundle.getBoolean("lists")
                    it.listOrder = bundle.getInt("listOrder")
                    it.applied = requireNotNull(bundle.getBundle("applied")).query()
                    it.draft = requireNotNull(bundle.getBundle("draft")).query()
                    it.panel = bundle.getString("panel")?.let(Panel::valueOf)
                    it.input = bundle.getString("input").orEmpty()
                }
            },
        )
    }
}

// 各类读取可能具有相同的查询条件。按用途、版本和条件区分，旧协程只能写回自己的容器。
private enum class Read { AUTHORS, TAGS, PREVIEW, SUGGESTIONS }

@Composable
private fun <T> localResult(
    revision: HomeRevision, query: VideoQuery, read: Read, load: suspend () -> T?,
): Result<T>? = key(revision, query, read) {
    var result by remember { mutableStateOf<Result<T>?>(null) }
    LaunchedEffect(Unit) {
        try {
            result = Result.success(requireNotNull(load()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            result = Result.failure(failure)
        }
    }
    result
}

@Composable
internal fun choices(
    repository: MediaLibraryRepository, revision: HomeRevision, query: VideoQuery, facet: Facet,
): Result<List<Candidate>>? {
    val base = query.without(facet)
    val read = if (facet == Facet.AUTHOR) Read.AUTHORS else Read.TAGS
    return localResult(revision, base, read) {
        val rows = repository.candidates(revision, base, facet) ?: return@localResult null
        val duplicates = rows.groupBy { it.name }.filterValues { it.size > 1 }
        val numbers = buildMap {
            duplicates.values.forEach { group ->
                group.sortedBy { it.key }.forEachIndexed { index, row -> put(row.key, index + 1) }
            }
        }
        rows.map {
            val name = it.name.ifBlank { if (facet == Facet.AUTHOR) "未知作者" else "未命名标签" }
            it.copy(name = numbers[it.key]?.let { number -> "#$number $name" } ?: name)
        }
    }
}

@Composable
internal fun preview(
    repository: MediaLibraryRepository, revision: HomeRevision, query: VideoQuery,
) = localResult(revision, query, Read.PREVIEW) {
    delay(120)
    repository.preview(revision, query)
}

@Composable
internal fun suggestions(repository: MediaLibraryRepository, revision: HomeRevision, query: VideoQuery): List<String> {
    val base = query.copy(keyword = "")
    return localResult(revision, base, Read.SUGGESTIONS) {
        repository.suggestions(revision, base)
    }?.getOrNull().orEmpty()
}
