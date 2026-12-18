package com.blitz.downloader.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.CheckedHistoryImage
import com.blitz.downloader.model.AiReferenceVideo
import com.blitz.downloader.model.groupAiReferenceVideos
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AiReferenceManageState(
    val videos: List<AiReferenceVideo> = emptyList(),
    val authorId: String = "",
    val authorName: String = "",
    val loading: Boolean = true,
    val busy: Boolean = false,
    val loadError: String? = null,
)

sealed interface AiReferenceManageEvent {
    data class Saved(val count: Int, val excluded: Boolean) : AiReferenceManageEvent
    data class Failed(val message: String) : AiReferenceManageEvent
}

internal data class HistoryImageCheck(
    val scope: Set<String>,
    val rows: List<CheckedHistoryImage> = emptyList(),
    val progress: String = "正在读取参考图…",
    val message: String? = null,
)

class AiReferenceManageViewModel(app: Application) : AndroidViewModel(app) {
    private val repository get() = (getApplication<Application>() as BlitzApp).aiTagSuggestionRepository
    private val _state = MutableStateFlow(AiReferenceManageState())
    val state = _state.asStateFlow()
    private val _events = MutableSharedFlow<AiReferenceManageEvent>()
    val events = _events.asSharedFlow()
    private var loadJob: Job? = null
    private var scan: Job? = null
    private val _check = MutableStateFlow<HistoryImageCheck?>(null)
    internal val check = _check.asStateFlow()

    internal fun checkImages(scope: Set<String>) {
        if (_state.value.busy || scope.isEmpty()) return
        scan?.cancel()
        _check.value = HistoryImageCheck(scope)
        scan = viewModelScope.launch {
            try {
                val rows = repository.historyImages.check(scope) { index, total ->
                    _check.update { it?.copy(progress = "正在检查视频 $index / $total") }
                }
                _check.value = HistoryImageCheck(scope, rows, progress = "")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _check.value = HistoryImageCheck(scope, progress = "", message = "无法检查，请检查文件权限后重试。")
            }
        }
    }

    internal fun closeCheck() {
        if (_state.value.busy) return
        scan?.cancel()
        _check.value = null
    }

    internal fun preview(row: CheckedHistoryImage) = repository.historyImages.preview(row)

    internal fun removeImages(ids: Set<String>) {
        val current = _check.value ?: return
        if (_state.value.busy || ids.isEmpty()) return
        val rows = current.rows.filter { it.removable && it.image.key in ids }
        if (rows.size != ids.size) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val count = repository.historyImages.remove(rows)
                val skipped = if (count < rows.size) "另有 ${rows.size - count} 张已变化，未删除。" else ""
                _check.value = HistoryImageCheck(current.scope, progress = "",
                    message = "已从历史参考中删除 $count 张图。$skipped\n文字反馈和学习资料已保留。")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _check.value = current.copy(message = e.message ?: "保存失败，请重新检查。")
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun load(sourceAwemeId: String) {
        if (loadJob?.isActive == true) return
        _state.update { it.copy(loading = true, loadError = null) }
        loadJob = viewModelScope.launch {
            try {
                val author = withContext(Dispatchers.IO) {
                    sourceAwemeId.takeIf(String::isNotBlank)?.let { repository.referenceAuthor(it) }
                }
                _state.update { it.copy(authorId = author?.videoAuthorSecUserId.orEmpty(), authorName = author?.userName.orEmpty()) }
                repository.observeReferenceRows().map(::groupAiReferenceVideos).flowOn(Dispatchers.Default)
                    .collect { videos -> _state.update { it.copy(videos = videos, loading = false, loadError = null) } }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                _state.update { it.copy(loading = false, loadError = error.message ?: error.javaClass.simpleName) }
            }
        }
    }

    fun setExcluded(awemeIds: Collection<String>, excluded: Boolean) {
        if (_state.value.busy || awemeIds.isEmpty()) return
        val ids = awemeIds.distinct()
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { repository.setReferencesExcluded(ids, excluded) }
                _events.emit(AiReferenceManageEvent.Saved(ids.size, excluded))
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                _events.emit(AiReferenceManageEvent.Failed(error.message ?: error.javaClass.simpleName))
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }
}
