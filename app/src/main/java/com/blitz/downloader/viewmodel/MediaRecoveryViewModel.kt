package com.blitz.downloader.viewmodel

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.*
import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.RecoveryInputs
import com.blitz.downloader.model.exactVideoCoverOptions
import com.blitz.downloader.service.MediaRecoveryService.Command
import com.blitz.downloader.service.MediaRecoveryService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class MediaRecoveryViewModel(app: Application): AndroidViewModel(app) {
    val repo = (app as BlitzApp).mediaRecovery
    private val dao = repo.dao
    val session = dao.latest().stateIn(viewModelScope,SharingStarted.Eagerly,null)
    val downloads = dao.downloadCount()
    val history = dao.history()
    val selected = MutableStateFlow<List<RecoveryCandidate>>(emptyList())
    val preview = MutableStateFlow<RecoveryPreview?>(null)
    val authorPlan = MutableStateFlow<LocalAuthorPlan?>(null)
    val albumPlan = MutableStateFlow<LocalAlbumPlan?>(null)
    internal val deletion = MutableStateFlow<UnmatchedDeletion?>(null)
    val deletionError = MutableStateFlow<String?>(null)
    fun previewFileDeletion(id: String, path: String) = perform(onFailure = { deletionError.value = it }) {
        deletion.value = repo.previewFileDeletion(id, path)
    }
    internal fun confirmDeletion(plan: UnmatchedDeletion) = perform(onFailure = {
        deletion.value = null
        deletionError.value = it
    }) {
        check(deletion.value == plan) { "请重新选择要删除的作品" }
        repo.deleteUnmatched(plan)
        deletion.value = null
    }
    val aliasPicker = MutableStateFlow<String?>(null)
    val authorAliases = dao.authorAliases()
    val authorDirectory = dao.authorDirectory()
    fun chooseAuthor(session: String, author: String, previous: RecoveryAuthorAlias?, target: RecoveryAuthor?) = perform {
        repo.localAuthor.setAlias(session, author, previous, target)
        aliasPicker.value = null
    }
    fun previewAuthor(session: String, author: String) = perform {
        authorPlan.value = repo.localAuthor.plan(session, author)
    }
    fun confirmAuthor(plan: LocalAuthorPlan) {
        if (authorPlan.value == plan && dispatch(Command.WriteLocalAuthor(plan))) authorPlan.value = null
    }
    fun previewAlbum(session: String, path: String) = perform {
        albumPlan.value = repo.planLocalAlbum(session, path)
    }
    fun confirmAlbum(plan: LocalAlbumPlan) {
        if (albumPlan.value == plan && dispatch(Command.WriteLocalAlbum(plan))) albumPlan.value = null
    }
    val error = MutableStateFlow("")
    val localBusy = MutableStateFlow(false)
    init { perform { repo.initialize() } }
    suspend fun lastScan() = dao.lastCompleteScan()
    suspend fun batchItems(id: String) = dao.items(id)
    fun errors(id: String, offset: Int) = dao.workErrors(id,offset)
    suspend fun detail(c: RecoveryCandidate) = dao.work(c.sessionId,c.awemeId)?.detailJson?.let {
        repo.gson.fromJson(it,com.blitz.downloader.model.RecoveryDetail::class.java)
    }
    fun counts(id: String) = combine(dao.workCount(id),dao.successCount(id)) { works,success -> works to success }
    fun pendingConfirmed(id: String) = dao.pendingConfirmed(id)
    fun unmatchedCounts(id: String) = dao.unmatchedCounts(id).distinctUntilChanged()
    fun page(id: String, states: List<String>, offset: Int) = dao.page(id,states,offset)
    fun inputs(candidate: RecoveryCandidate) = if (candidate.groupKey.isBlank()) null else
        repo.gson.fromJson(candidate.inputsJson, com.blitz.downloader.model.RecoveryInputs::class.java).exactVideoCoverOptions()
    internal fun rankedUnmatched(id: String) = combine(dao.unboundPaths(id).distinctUntilChanged(),
        dao.remoteOnly(id).distinctUntilChanged(), dao.knownNicknames().distinctUntilChanged()) {
        files, works, names -> rankUnmatched(files, works, names, repo.gson)
    }.flowOn(Dispatchers.Default)

    fun unbound(id: String, offset: Int) = dao.unbound(id,offset)
    fun setGrant(uri: Uri) = perform { repo.access.grant(uri); selected.value = emptyList(); preview.value = null }
    fun attach(id: String,path: String,input: String) = perform { repo.attach(id,path,input) }
    fun exclude(c: RecoveryCandidate) = perform {
        repo.review(c,false)
        selected.update { rows -> rows.filterNot { it.awemeId == c.awemeId } }
    }
    fun confirmReady(rows: List<RecoveryCandidate>) = perform { rows.filter { it.state == "READY" }.forEach { repo.review(it,true) } }
    fun toggle(c: RecoveryCandidate) {
        if (c.state != "CONFIRMED") return
        selected.update { if (c in it) it - c else it.filterNot { row -> row.awemeId == c.awemeId } + c }
    }
    fun prepare() = perform { preview.value = repo.writer.preview(selected.value) }
    fun start(action: MediaRecoveryService.Action, id: String) = dispatch(Command.Task(action,id))
    fun confirmAndWrite(c: RecoveryCandidate, selection: RecoveryInputs) = dispatch(Command.ConfirmAndWrite(c,selection))
    fun writeConfirmed(id: String, rows: List<RecoveryCandidate>) {
        if (rows.isNotEmpty() && rows.all { it.sessionId == id }) dispatch(Command.WriteConfirmed(rows.toList()))
    }
    fun writePreview(frozen: RecoveryPreview) = dispatch(Command.WritePreview(frozen))

    private fun dispatch(command: Command): Boolean =
        try {
            MediaRecoveryService.start(getApplication(),command)
            error.value = ""
            preview.value = null
            selected.value = emptyList()
            true
        } catch (e: Exception) {
            error.value = e.localizedMessage.orEmpty()
            false
        }

    fun pause() { val app = getApplication<Application>(); app.stopService(Intent(app,MediaRecoveryService::class.java)) }
    fun report(uri: Uri) = perform {
        val sessions = dao.sessions()
        val batches = dao.history().first()
        val report = mapOf("schemaVersion" to 1,"sessions" to sessions.map { s ->
            mapOf("session" to s.sessionId,"generation" to s.generation,"state" to s.state,"files" to s.fileCount,
                "works" to dao.works(s.sessionId).map { w ->
                    mapOf("awemeId" to w.awemeId,"lookup" to w.state,"httpStatus" to w.httpCode,
                        "candidates" to dao.candidates(s.sessionId,w.awemeId).map { c ->
                            mapOf("main" to inputs(c)?.main,"method" to c.method,"reason" to c.reason,"review" to c.state)
                        })
                })
        },"batches" to batches.map { batch ->
            val items = dao.items(batch.batchId)
            mapOf("id" to batch.batchId,"status" to batch.state,"backup" to batch.backupLocator,
                "planned" to items.size,"inserted" to batch.inserted,"skipped" to batch.skipped,
                "stale" to items.count { it.state == "STALE" },"failed" to items.count { it.state == "FAILED" },
                "pending" to items.count { it.state == "PENDING" },"reason" to batch.errorCode,"items" to items.map {
                    mapOf("awemeId" to it.awemeId,"main" to repo.gson.fromJson(it.payloadJson,DownloadedVideoEntity::class.java).filePath,
                        "state" to it.state,"rowId" to it.rowId)
                })
        })
        checkNotNull(getApplication<Application>().contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use {
            repo.gson.toJson(report,it)
        }
    }
    private fun perform(onFailure: (String) -> Unit = { error.value = it }, block: suspend () -> Unit) {
        if (!localBusy.compareAndSet(false,true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try { error.value = ""; block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { onFailure(e.localizedMessage?.take(150) ?: "操作失败") }
            finally { localBusy.value = false }
        }
    }
}
