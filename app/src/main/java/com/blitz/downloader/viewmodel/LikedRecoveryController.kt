package com.blitz.downloader.viewmodel

import android.net.Uri
import com.blitz.downloader.api.DouyinUrlParser
import com.blitz.downloader.data.IndexMatchProgress
import com.blitz.downloader.data.LikedIndexRecovery
import com.blitz.downloader.data.MediaRecoveryRepository
import com.blitz.downloader.data.db.IndexedAuthorHint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class LikedRecoveryState(
    val running: Boolean = false, val progress: IndexMatchProgress? = null, val error: String? = null,
    val needsGrant: Boolean = false, val authors: List<IndexedAuthorHint> = emptyList(),
    val offset: Int = 0, val more: Boolean = false,
    val fromBeginning: Boolean = false,
)

internal class LikedRecoveryController(
    private val scope: CoroutineScope, private val repo: MediaRecoveryRepository,
    private val pageComplete: (Int, IndexMatchProgress) -> Unit,
) {
    private val recovery = LikedIndexRecovery(repo)
    private val mutable = MutableStateFlow(LikedRecoveryState())
    val state = mutable.asStateFlow()
    private var owner: String? = null
    private var account = ""
    private var task: Job? = null
    private var readingHints: Job? = null

    fun open(raw: String) {
        val selected = DouyinUrlParser.parseExpandedUrl(raw).secUserId
        if (selected != owner || repo.scope() != account) {
            clear()
            owner = selected
            account = repo.scope()
        }
        if (owner == null) mutable.update { it.copy(error = "请在地址栏填写点赞列表的用户主页") }
        else loadAuthors(0)
    }

    fun clear(keepOwner: String? = null) {
        if (keepOwner != null && owner == keepOwner && account == repo.scope()) return
        stop()
        readingHints?.cancel()
        owner = null
        mutable.value = LikedRecoveryState()
    }

    fun stop() {
        task?.cancel()
        task = null
        mutable.update { it.copy(running = false) }
    }

    fun resumeWithGrant(tree: Uri) {
        if (state.value.needsGrant) start(state.value.fromBeginning, tree)
    }

    fun start(fromBeginning: Boolean, tree: Uri? = null) {
        val selected = owner ?: return
        if (task?.isActive == true) return
        val auth = repo.scope()
        if (auth != account) open(ListDownloadViewModel.authorPostsUrl(selected))
        mutable.update { it.copy(running = true, progress = null, error = null, needsGrant = false, fromBeginning = fromBeginning) }
        task = scope.launch {
            try {
                var last = IndexMatchProgress()
                var page = 0
                withContext(Dispatchers.IO) {
                    tree?.let(repo.access::grant)
                    recovery.run(selected, { check(repo.scope() == auth) { "登录状态已变化，请重新匹配" } }, fromBeginning) { progress ->
                        withContext(Dispatchers.Main) {
                            mutable.update { it.copy(progress = progress) }
                            if (progress.processed > last.processed) {
                                pageComplete(++page, progress.copy(added = progress.added - last.added,
                                    updated = progress.updated - last.updated, review = progress.review - last.review,
                                    hints = progress.hints - last.hints))
                            }
                            last = progress
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                mutable.update { it.copy(error = e.message ?: "索引匹配失败", needsGrant = e is SecurityException) }
            } finally {
                if (isActive) {
                    mutable.update { it.copy(running = false) }
                    loadAuthors(0)
                }
            }
        }
    }

    fun loadAuthors(offset: Int) {
        val selected = owner ?: return
        readingHints?.cancel()
        readingHints = scope.launch {
            try {
                val start = offset.coerceAtLeast(0)
                val authors = withContext(Dispatchers.IO) { recovery.authors(selected, start, PAGE_SIZE + 1) }
                if (account == repo.scope()) mutable.update {
                    it.copy(authors = authors.take(PAGE_SIZE), offset = start, more = authors.size > PAGE_SIZE)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutable.update { it.copy(error = e.message ?: "读取作者线索失败") } }
        }
    }

    companion object { const val PAGE_SIZE = 12 }
}
