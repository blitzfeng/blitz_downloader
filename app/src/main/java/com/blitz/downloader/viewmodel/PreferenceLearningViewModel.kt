package com.blitz.downloader.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.PreferenceOverview
import com.blitz.downloader.data.StudyPreview
import com.blitz.downloader.data.describe
import com.blitz.downloader.data.StudyPlanner
import com.blitz.downloader.data.VisualPlan
import com.blitz.downloader.data.ThresholdFusion
import com.blitz.downloader.data.withCompositeScopes
import com.blitz.downloader.data.FusionOption
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import com.blitz.downloader.model.StudyKind
import com.blitz.downloader.data.PreferenceReview
import com.blitz.downloader.data.PreferenceSourceReview
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.model.PreferenceRuleOverride
import com.blitz.downloader.service.PreferenceLearningService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class PreferenceLearningViewModel(app: Application) : AndroidViewModel(app) {
    private val repository = (app as BlitzApp).aiPreferenceRepository
    val runs = repository.observeRuns().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val profiles = repository.observeProfiles().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    internal data class State(
        val overview: PreferenceOverview? = null,
        val preview: StudyPreview? = null,
        val fusions: Map<Long,FusionOption> = emptyMap(),
        val review: PreferenceReview? = null,
        val sourceDescriptions: Map<String, PreferenceSourceReview> = emptyMap(),
        val filterTags: List<TagEntity>? = null,
        val tagNames: Map<Long,String> = emptyMap(),
        val excludedTagIds: Set<Long> = emptySet(),
        val configured: Boolean = false,
        val busy: Boolean = false,
        val message: String? = null,
    )

    private val mutable = MutableStateFlow(State())
    internal val state = mutable.asStateFlow()

    private val refreshIndex = MutableStateFlow(0)
    init {
        refresh()
        viewModelScope.launch {
            combine(profiles,refreshIndex) { versions,_ -> versions }.collectLatest { versions ->
                val options = try {
                    if (versions.isEmpty()) emptyMap() else ThresholdFusion(repository).options()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyMap() }
                mutable.value = mutable.value.copy(fusions=options)
            }
        }
    }

    fun previewUpdate(tag: Long) = action {
        val plan = com.blitz.downloader.data.RuleUpdates(repository).preview(tag,mutable.value.excludedTagIds)
        mutable.value = mutable.value.copy(preview=plan)
    }

    private suspend fun readOverview() {
        val overview = repository.overview()
        val names = repository.db.tagDao().getAllEntities().withCompositeScopes().associate { it.id to it.tagName }
        mutable.value = mutable.value.copy(overview = overview, configured = repository.serviceConfigured(), tagNames = names)
    }

    fun refresh() = action { readOverview(); refreshIndex.value++ }

    internal fun fuse(option: FusionOption, onStarted: (String) -> Unit) = action {
        val id = ThresholdFusion(repository).enqueue(option)
        if (!PreferenceLearningService.start(getApplication(),id,false)) {
            repository.dao.cancelQueued(id)
            error("另一个 AI 任务正在运行，稍后可从任务列表重试")
        }
        onStarted(id)
    }

    fun dismissExpired(id: String?, done: () -> Unit) = action {
        repository.dao.dismissExpired(id)
        done()
    }

    fun withdrawFusion(version: Long) = action {
        repository.withdrawFusion(version)
        mutable.value = mutable.value.copy(review = repository.review(version))
        readOverview()
    }

    fun openTagFilter() = action {
        mutable.value = mutable.value.copy(filterTags = repository.learningTags())
    }

    fun closeTagFilter(excludedTagIds: Set<Long> = mutable.value.excludedTagIds) {
        mutable.value = mutable.value.copy(filterTags = null, excludedTagIds = excludedTagIds)
    }

    fun plan(kinds: Set<StudyKind>, onlyTag: Long? = null) = action {
        val preview = StudyPlanner(repository).preview(kinds,mutable.value.excludedTagIds,onlyTag=onlyTag)
        mutable.value = mutable.value.copy(preview = preview)
    }

    fun synthesis(tag: Long?, onReady: () -> Unit) = action {
        val preview = StudyPlanner(repository).preview(setOf(StudyKind.VIDEO),mutable.value.excludedTagIds,true,tag)
        mutable.value = mutable.value.copy(preview=preview)
        onReady()
    }

    fun restoreIndividual(version: Long) = action {
        repository.restoreIndividual(version)
        mutable.value = mutable.value.copy(review = repository.review(version))
        readOverview()
    }

    internal suspend fun findings(run: String) = repository.videos.learned(run).entries.joinToString("\n") {
        (plan,result) -> "${plan.label}\n${result.describe()}"
    }

    fun closePlan() { mutable.value = mutable.value.copy(preview = null) }

    internal suspend fun diagnostics(id: String) = repository.dao.diagnostics(id)

    internal suspend fun visualPreview(preview: StudyPreview, tags: Set<Long>) =
        StudyPlanner(repository).previewVisual(preview,tags)

    internal fun confirm(pictures: Set<Long>, selected: List<com.blitz.downloader.data.VideoPlan>,
                         tags: Set<Long>,feedback:Set<Long> = emptySet(), visuals: Map<Long,VisualPlan>? = null,
                         onStarted: (String) -> Unit) = action {
        val preview = checkNotNull(mutable.value.preview)
        val queue = StudyPlanner(repository).confirm(preview,pictures,selected,tags,feedback,visuals)
        if (!PreferenceLearningService.start(getApplication(),queue.first(),false,queue)) {
            queue.forEach { repository.dao.cancelQueued(it) }
            closePlan()
            error("另一个 AI 任务正在运行或系统不允许启动，可稍后在任务中继续")
        }
        closePlan()
        onStarted(if (preview.update == null) queue.first() else queue.last())
    }

    internal fun start(
        id: String,
        retryUncertain: Boolean,
        onRetryConfirmationRequired: (() -> Unit)? = null,
        onStarted: () -> Unit,
    ) = action {
        if (!retryUncertain && repository.hasUncertainNode(id)) {
            onRetryConfirmationRequired?.invoke()
            return@action
        }
        check(repository.serviceConfigured()) { "请返回设置启用 AI 并配置服务" }
        check(PreferenceLearningService.start(getApplication(), id, retryUncertain)) { "另一个 AI 批量任务正在运行，或系统暂不允许启动" }
        closePlan()
        onStarted()
    }

    fun cancel() = PreferenceLearningService.cancelLearning()

    fun review(version: Long) = action {
        val result = repository.review(version)
        mutable.value = mutable.value.copy(review = result, sourceDescriptions = emptyMap())
    }

    fun sources(ids: List<String>) = action {
        val descriptions = repository.sourceDetails(ids)
        mutable.value = mutable.value.copy(sourceDescriptions = mutable.value.sourceDescriptions + descriptions)
    }

    fun edit(version: Long, key: String, edit: PreferenceRuleOverride, onSaved: () -> Unit = {}) = action {
        repository.editRule(version, key, edit)
        mutable.value = mutable.value.copy(review = repository.review(version))
        onSaved()
    }

    fun copyAsDraft(version: Long, onCopied: (Long) -> Unit) = action {
        val draftVersion = repository.copyAsDraft(version)
        mutable.value = mutable.value.copy(review = repository.review(draftVersion), sourceDescriptions = emptyMap())
        onCopied(draftVersion)
    }

    fun activate(version: Long) = action {
        val success = repository.activate(version)
        mutable.value = mutable.value.copy(review = repository.review(version))
        readOverview()
        check(success) { "请检查待核实规则是否已确认，并确认版本仍兼容当前资料" }
    }

    fun deleteArchived(version: Long, onDeleted: () -> Unit) = action {
        check(repository.deleteArchived(version)) { "该版本已变更或已删除，仅可删除已归档的版本" }
        mutable.value = mutable.value.copy(review = null, sourceDescriptions = emptyMap())
        onDeleted()
        readOverview()
    }

    fun recoverThresholdOnlyVersion(version: Long) = action {
        check(repository.recoverThresholdOnlyVersion(version)) { "无法确认只有门槛样例发生变化，请用当前资料生成新草稿" }
        mutable.value = mutable.value.copy(review = repository.review(version))
        readOverview()
    }

    fun clearMessage() { mutable.value = mutable.value.copy(message = null) }

    private fun action(block: suspend () -> Unit) {
        if (mutable.value.busy) return
        mutable.value = mutable.value.copy(busy = true, message = null)
        viewModelScope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.value = mutable.value.copy(message = error.message ?: "操作失败") }
            finally { mutable.value = mutable.value.copy(busy = false) }
        }
    }
}
