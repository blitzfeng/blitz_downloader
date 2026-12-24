package com.blitz.downloader.viewmodel

import com.blitz.downloader.model.CompositeScope
import com.blitz.downloader.model.Attribution
import com.blitz.downloader.data.withCompositeScopes

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.BatchReviewSelection
import com.blitz.downloader.data.CheckedFrame
import com.blitz.downloader.data.ThresholdFrameAudit
import com.blitz.downloader.data.ThresholdPreparation
import com.blitz.downloader.data.ThresholdReviewState
import com.blitz.downloader.data.ThresholdVideo
import com.blitz.downloader.data.SampleFilter
import com.blitz.downloader.data.SampleCursor
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.data.db.TagThresholdExamples
import com.blitz.downloader.model.ThresholdReference
import com.blitz.downloader.model.ThresholdSupplements
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class TagThresholdViewModel(
    app: Application,
    private val savedState: SavedStateHandle,
) : AndroidViewModel(app) {
    private val repository = (app as BlitzApp).tagThresholdRepository
    private val audit = ThresholdFrameAudit(app, (app as BlitzApp).database)
    private var scan: Job? = null
    private val _state = MutableStateFlow(TagThresholdState(
        commonRules = AppSettings.getCommonThresholdRules(app),
        openId = savedState["review"],
    ))
    val state = _state.asStateFlow()
    private var loaded = false
    private var ids: List<String>? = null

    init {
        viewModelScope.launch {
            repository.observeReviews().catch {
                _state.update { it.copy(message = "无法读取优选记录") }
            }.collect { rows -> _state.update { it.copy(reviews = rows) } }
        }
    }

    fun load(key: String?) = task {
        if (loaded) return@task
        ids = key?.let { withContext(Dispatchers.IO) { BatchReviewSelection.read(getApplication(), key) } }
        val tags = repository.ordinaryTags().let { if(key==null) it.withCompositeScopes() else it }
        _state.update { it.copy(tags = tags, fromSelection = key != null, model = repository.configuredModel()) }
        val tag = tags.firstOrNull { it.id == savedState.get<Long>("tag") }
            ?: tags.firstOrNull { it.tagName == "纯欲" } ?: tags.firstOrNull()
        loadTag(tag)
        _state.value.openId?.let { updateReviewMedia(it) }
        if (key != null && ids == null) {
            _state.update { it.copy(message = "所选视频已过期，请回管理页重新多选") }
        }
        loaded = true
    }

    fun chooseTag(tag: TagEntity) = task { loadTag(tag) }

    fun checkFrames(tagId: Long?) {
        if (_state.value.busy) return
        scan?.cancel()
        _state.update { it.copy(check = FrameCheckState(tagId), message = null) }
        scan = viewModelScope.launch {
            try {
                val rows = audit.check(tagId) { index, count ->
                    _state.update { state -> state.copy(check = state.check?.copy(progress = "正在检查样例 $index / $count")) }
                }
                _state.update { it.copy(check = FrameCheckState(tagId, rows, progress = "")) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(check = FrameCheckState(tagId, progress = "", result = "读取失败，请检查文件权限后重试。")) }
            }
        }
    }

    fun closeCheck() {
        if (_state.value.busy) return
        scan?.cancel()
        _state.update { it.copy(check = null, message = null) }
    }

    fun deleteFrames(ids: Set<String>) = task {
        val check = _state.value.check ?: return@task
        val rows = check.rows.filter { it.id in ids && it.removable }
        require(rows.isNotEmpty() && rows.size == ids.size) { "选择已变化，请重新检查" }
        val removed = audit.remove(rows)
        val skipped = rows.size - removed
        val result = buildString {
            append("已删除 $removed 张门槛图。")
            if (skipped > 0) append("有 $skipped 张资料已变化或不可用，已跳过。")
            append("重新检查可查看自动补选结果，也可返回样例指定画面。")
        }
        _state.update { it.copy(check = FrameCheckState(check.tagId, progress = "", result = result)) }
    }

    fun saveCommonRules(text: String) {
        val app = getApplication<Application>()
        AppSettings.setCommonThresholdRules(app, text)
        _state.update { it.copy(commonRules = AppSettings.getCommonThresholdRules(app)) }
    }

    private suspend fun loadTag(tag: TagEntity?) {
        savedState["tag"] = tag?.id
        val examples = tag?.let { repository.examples(it.id) }
        val excellent = tag?.let { repository.excellent(it.id) }.orEmpty()
        val supplements = tag?.let { repository.supplements(it.id) } ?: ThresholdSupplements()
        val media = repository.videos(listOfNotNull(examples?.upperVideoId, examples?.lowerVideoId) +
            (excellent + supplements.all).map { it.videoId })
        val annotations=if(tag!=null && CompositeScope.isGroup(tag.id)) repository.annotations(tag.id) else emptyMap()
        val configured=repository.configuredGroups()
        val preparation = if (tag != null && ids != null) repository.prepare(tag.id, ids.orEmpty()) else null
        _state.update {
            it.copy(tag = tag, examples = examples, excellent = excellent, supplements = supplements,
                examplesMedia = media.associateBy { video -> video.id },
                preparation = preparation, annotations=annotations,configuredGroups=configured)
        }
    }

    suspend fun sampleTags() = repository.sampleTags()
    suspend fun samplePage(filter: SampleFilter, after: SampleCursor?) = repository.samplePage(filter, after)
    suspend fun selectedVideos(ids: List<String>) = repository.selectedVideos(ids)

    fun removeMainExamples(expected: TagThresholdExamples) = task {
        repository.removeMainExamples(expected)
        loadTag(_state.value.tag)
        _state.update { it.copy(message = "已移除主样例，无其他引用的云端视频将自动清理") }
    }

    fun saveExamples(examples: TagThresholdExamples, excellent: List<ThresholdReference>, supplements: ThresholdSupplements,annotations:Map<String,Attribution>?=null) = task {
        repository.saveExamples(examples, excellent, supplements,annotations)
        loadTag(_state.value.tag)
        _state.update { it.copy(
            message = if(CompositeScope.isGroup(examples.tagId)) "已保存综合样例。学习时按勾选上传，综合临界仅人工复核。" else "已保存门槛样例。学习时按勾选上传，自动复核只用两条主样例。无引用的旧副本会自动清理。",
            savedExamplesCount = it.savedExamplesCount + 1,
        ) }
    }

    fun create() = task {
        val tag = _state.value.tag ?: return@task
        val id = repository.create(tag.id, ids.orEmpty())
        showReview(id)
        repository.run(id)
    }

    fun open(id: String) = task { showReview(id) }

    private suspend fun showReview(id: String) {
        savedState["review"] = id
        _state.update { it.copy(openId = id, reviewMedia = emptyMap()) }
        updateReviewMedia(id)
    }

    private suspend fun updateReviewMedia(id: String) {
        val input = _state.value.reviews.firstOrNull { it.row.id == id }?.input ?: repository.readReview(id)?.input ?: return
        val media = repository.videos(input.candidates + input.references.values.map { it.videoId })
        _state.update { it.copy(reviewMedia = media.associateBy { video -> video.id }) }
    }

    fun closeReview() {
        savedState["review"] = null
        _state.update { it.copy(openId = null, message = null, reviewMedia = emptyMap()) }
    }

    fun continueReview(id: String) = task { repository.run(id) }

    fun setSelected(id: String, videoId: String, value: Boolean) = task { repository.setSelected(id, videoId, value) }

    fun setBelow(id: String, videoId: String, value: Boolean) = task { repository.setBelow(id, videoId, value) }

    fun confirm(id: String) = task {
        val result = repository.confirm(id)
        val message = if (result.skipped == 0) "已给 ${result.saved} 条视频加「夯」"
        else "已给 ${result.saved} 条视频加「夯」，${result.skipped} 条因状态变化而跳过"
        if (result.saved > 0) com.blitz.downloader.activity.BatchTagReviewResultState.notifyOpened()
        _state.update { it.copy(message = message) }
    }

    fun frame(id: String, code: String, index: Int) = repository.frame(id, code, index)

    private fun task(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                _state.update { it.copy(message = when (failure) {
                    is IllegalStateException, is IllegalArgumentException -> failure.message ?: "操作失败，请重试"
                    else -> "本地读取或保存失败，请重试"
                }) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }
}

internal data class FrameCheckState(
    val tagId: Long?,
    val rows: List<CheckedFrame> = emptyList(),
    val progress: String = "正在读取门槛样例…",
    val result: String? = null,
)

internal data class TagThresholdState(
    val check: FrameCheckState? = null,
    val commonRules: String? = null,
    val tags: List<TagEntity> = emptyList(),
    val annotations:Map<String,Attribution> = emptyMap(),
    val configuredGroups:Set<Long> = emptySet(),
    val tag: TagEntity? = null,
    val examples: TagThresholdExamples? = null,
    val excellent: List<ThresholdReference> = emptyList(),
    val supplements: ThresholdSupplements = ThresholdSupplements(),
    val examplesMedia: Map<String, ThresholdVideo> = emptyMap(),

    val fromSelection: Boolean = false,
    val preparation: ThresholdPreparation? = null,
    val model: String? = null,
    val reviews: List<ThresholdReviewState> = emptyList(),
    val openId: String? = null,
    val reviewMedia: Map<String, ThresholdVideo> = emptyMap(),
    val savedExamplesCount: Int = 0,
    val busy: Boolean = false,
    val message: String? = null,
) {
    val opened get() = reviews.firstOrNull { it.row.id == openId }
}
