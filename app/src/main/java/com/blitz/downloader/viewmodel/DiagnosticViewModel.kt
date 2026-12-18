package com.blitz.downloader.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.*
import com.blitz.downloader.data.db.*
import com.blitz.downloader.service.AiWorkGate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal data class DiagnosticState(
    val busy: Boolean = false, val message: String = "", val row: VideoAiAnalysisEntity? = null,
    val dossier: Dossier? = null, val history: List<VideoAiAnalysisEntity> = emptyList(),
    val tags: Map<String,String> = emptyMap(), val previous: DiagnosticEvent? = null,
    val pending: Boolean = false, val replies: Set<String> = emptySet(),
    val extra: Pair<Attachment,ByteArray>? = null, val plan: SendPlan? = null,
    val excluded: List<ExcludedWork> = emptyList(),
    val cleanup: List<ArchiveManifest> = emptyList(), val total: Long = 0,
)

internal class DiagnosticViewModel(private val app: Application) : AndroidViewModel(app) {
    private val db = (app as BlitzApp).database
    private val dao = db.videoAiAnalysisDao()
    private val archive = DiagnosticStorage.archive(app)
    private val session = DiagnosticSession(app,db)
    val state = MutableStateFlow(DiagnosticState())
    private var job: Job? = null
    private val current get() = requireNotNull(state.value.dossier)
    private fun runTask(reload: Boolean = false, sending: Boolean = false, block: suspend () -> Unit) {
        if (state.value.busy) return
        state.update { it.copy(busy = true,message = "",plan = null) }
        job = viewModelScope.launch(Dispatchers.IO) {
            try { block() }
            catch (e: Exception) {
                val message = when {
                    e is CancellationException && sending -> "已取消，发送后可能已计费"
                    e is CancellationException -> "已取消"
                    else -> e.message ?: "操作失败，请检查权限和空间"
                }
                state.update { it.copy(message = message) }
            } finally {
                try {
                    if (reload) withContext(NonCancellable) { state.value.row?.let { load(it) } }
                } catch (_: Exception) {
                    state.update { it.copy(message = "刷新记录失败，请重新打开核对结果，避免重复发送。") }
                } finally {
                    state.update { it.copy(busy = false) }
                }
            }
        }
    }
    fun cancel() { job?.cancel() }
    fun init(id: Long) = runTask {
        val tags = db.tagDao().getAllEntities().filter { it.enableAi && !it.categoryOnly && it.id > 0 }
        state.update { it.copy(tags = tags.associate { t -> t.id.toString() to t.tagName }) }
        if (id == 0L) {
            val page = dao.history(Long.MAX_VALUE)
            state.update { it.copy(history = page,total = DiagnosticStorage.root(app).walkTopDown()
                .onEnter { f -> f.absoluteFile == f.canonicalFile }.filter { f -> f.isFile && f.absoluteFile == f.canonicalFile }.sumOf { f -> f.length() }) }
        } else load(requireNotNull(dao.getById(id)))
    }
    fun more() = runTask {
        val page = dao.history(state.value.history.last().id)
        state.update { it.copy(history = it.history + page,message = if (page.isEmpty()) "已到末尾" else "") }
    }
    private suspend fun load(row: VideoAiAnalysisEntity) {
        val id = row.analysisUuid
        val opened = runCatching { archive.open(id ?: error("仅历史摘要，没有原始输入"),row.awemeId) }
        val d = opened.getOrNull()
        val excluded = d?.takeIf { it.usable }?.let { session.excludedWorks(it.snapshot) }.orEmpty()
        state.update { old -> old.copy(row = row,dossier = d, excluded = excluded,
            pending = id != null && DiagnosticStorage.file(app,id,"snapshot").baseFile.exists(),
            replies = d?.events.orEmpty().filter { DiagnosticStorage.file(app,it.id,"reply").baseFile.exists() }.map { it.id }.toSet(),
            previous = d?.takeIf { it.usable }?.let { session.previous(it) },
            message = opened.exceptionOrNull()?.message ?: old.message) }
    }
    fun retry() = runTask(true) {
        val row = requireNotNull(state.value.row)
        DiagnosticStorage.retry(app,requireNotNull(row.analysisUuid),row.awemeId)
    }
    fun retryAnswer(e: DiagnosticEvent) = runTask(true) { session.retrySave(current,e) }
    fun preview(question: String, targets: List<String>, agent: Boolean, continuing: Boolean,
                selected: List<Attachment>, summary: Boolean, reviewId: String?, history: List<String>, retry: String?) = runTask {
        require(DiagnosticStorage.safe(app,question) == question) { "问题含链接或敏感信息，请移除" }
        val plan = DiagnosticPrompts.plan(current,question,targets,agent,
            if (continuing) requireNotNull(state.value.previous) else null,selected,summary,reviewId,history,session.epoch(),retry)
        val excluded = session.excludedWorks(current.snapshot)
        state.update { it.copy(plan = plan, excluded = excluded) }
    }
    fun dismissPlan() = state.update { it.copy(plan = null) }
    fun dismissCleanup() = state.update { it.copy(cleanup = emptyList()) }
    fun saveCheck(targets: List<String>) = runTask(true) {
        val d = current
        val s = d.snapshot
        require(d.usable && targets.isNotEmpty())
        archive.publish(s,DiagnosticEvent(s.analysisUuid,"diagnoses",order = d.events.size+1,
            state = "离线检查",targets = targets,findings = targets.associateWith(s::localCheck)))
    }
    fun send(plan: SendPlan) = runTask(reload = true, sending = true) { session.send(current,plan) }
    suspend fun originalVideo(): Uri? {
        val video = db.downloadedVideoDao().getByAwemeId(current.snapshot.awemeId) ?: return null
        return DownloadedMediaReadResolver(app).uriFor(video.filePath)
    }
    fun useFrame(ms: Long, bytes: ByteArray) {
        val picture = DiagnosticStorage.picture("原视频补图 · 首次未发送 · ${ms}ms",bytes,
            if (current.snapshot.provider == "openai") "high" else "MEDIA_RESOLUTION_MEDIUM",ms)
        state.update { it.copy(extra = picture to bytes) }
    }
    fun correct(tag: String, reason: String, selected: List<Attachment>, extra: Boolean, learn: Boolean, revoke: Boolean) = runTask(true) {
        val d = current
        val s = d.snapshot
        require(d.usable && tag in s.vocabulary && (revoke || reason.isNotBlank()))
        val addition = state.value.extra?.takeIf { extra && !revoke }
        val pictures = if (revoke) emptyList() else selected.filter { it.label.startsWith("图") } + listOfNotNull(addition?.first)
        val e = DiagnosticEvent(s.analysisUuid,"corrections",order = d.events.size+1,state = if (revoke) "撤销" else "确认",
            question = if (revoke) "" else DiagnosticStorage.safe(app,reason),pictures = pictures,learn = !revoke && learn,targets = listOf(tag))
        archive.publish(s,e,addition?.let { mapOf(it.first.path to it.second) }.orEmpty())
        db.withTransaction {
            val before = dao.reviewedCorrections(s.awemeId).filter { it.analysisUuid == s.analysisUuid && it.tagId == tag.toLong() }
            dao.saveCorrection(DiagnosticCorrection(s.analysisUuid,tag.toLong(),e.id,s.awemeId,e.question,
                archiveJson.toJson(pictures),e.learn,revoke))
            val after = dao.reviewedCorrections(s.awemeId).filter { it.analysisUuid == s.analysisUuid && it.tagId == tag.toLong() }
            if (before.map { it.reason to it.imagesJson } != after.map { it.reason to it.imagesJson })
                PreferenceSourceInvalidation(db).casesChanged(setOf(s.awemeId))
        }
        if (revoke) AppSettings.resetThreads(app)
        state.update { it.copy(extra = null,message = if (revoke) "已撤销" else "已保留，请回原审核页确认标签") }
    }
    fun previewCleanup(older: Boolean) = runTask {
        val eligible = mutableListOf<ArchiveManifest>()
        var before = Long.MAX_VALUE
        while (true) {
            val page = dao.history(before)
            if (page.isEmpty()) break
            before = page.last().id
            for (row in page) {
                val id = row.analysisUuid ?: continue
                if (older && System.currentTimeMillis() - row.createdAtMillis <= 604800000L) continue
                val d = runCatching { archive.open(id,row.awemeId) }.getOrNull() ?: continue
                if (d.usable && !d.protected) eligible += d.manifest
            }
        }
        state.update { it.copy(cleanup = eligible,message = if (eligible.isEmpty()) "无可清理档案" else "") }
    }
    fun clear(items: List<ArchiveManifest>) = runTask {
        val owner = newUuid()
        require(AiWorkGate.acquire(owner)) { "AI 任务进行中" }
        try {
            AppSettings.resetThreads(app)
            items.forEach { m ->
                val d = archive.open(m.analysisUuid,m.awemeId)
                require(m == d.manifest)
                archive.clear(d.snapshot)
                d.events.forEach { e ->
                    DiagnosticStorage.file(app,e.id,"chain").delete()
                    DiagnosticStorage.file(app,e.id,"reply").delete()
                }
            }
            state.update { it.copy(cleanup = emptyList(),dossier = null,message = "已清理本地档案，云端留存不受影响",
                total = (it.total - items.sumOf { m -> m.files.sumOf { f -> f.bytes.toLong() } }).coerceAtLeast(0)) }
        } finally { AiWorkGate.release(owner) }
    }
}
