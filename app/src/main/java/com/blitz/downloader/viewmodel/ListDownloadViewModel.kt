package com.blitz.downloader.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.net.Uri
import com.blitz.downloader.data.RecoveryListSource
import com.blitz.downloader.data.LoadedRecoveryPage
import com.blitz.downloader.data.ListPageRecovery
import com.blitz.downloader.data.RecoveryPageTotals
import com.blitz.downloader.model.RecoveryNames
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.api.AwemeItem
import com.blitz.downloader.api.AwemeMapper
import com.blitz.downloader.api.DouyinApiClient
import com.blitz.downloader.api.DouyinAuthException
import com.blitz.downloader.api.DouyinCollectsFolderRow
import com.blitz.downloader.api.DouyinListApi
import com.blitz.downloader.api.DouyinPageKind
import com.blitz.downloader.api.DouyinParser
import com.blitz.downloader.api.DouyinUrlParser
import com.blitz.downloader.config.AppConfig
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.DownloadMediaType
import com.blitz.downloader.data.DownloadSourceType
import com.blitz.downloader.data.DownloadedVideoRepository
import com.blitz.downloader.data.LikedListIndexCoordinator
import com.blitz.downloader.data.LikedListIndexRepository
import com.blitz.downloader.data.db.LikedListIndexItemEntity
import com.blitz.downloader.data.db.LikedListIndexSessionState
import com.blitz.downloader.download.DownloadEvents
import com.blitz.downloader.download.DownloadJob
import com.blitz.downloader.download.DownloadRecordMeta
import com.blitz.downloader.download.DownloadService
import com.blitz.downloader.model.VideoItemUiModel
import com.blitz.downloader.util.DouyinCookieSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 批量下载页的网络与数据库操作载体。
 *
 * 承载：列表接口取数与分页、Cookie 同步与登录态失效重试、下载入库元数据组装与前台服务提交、
 * 下载完成事件收集、以及「已下载」标记的整表回查。Fragment 只负责渲染与弹窗。
 *
 * **选中状态的唯一权威是 [selectedIds]**（以及 [imageSelections]）。[VideoItemUiModel.isSelected]
 * 与 [VideoItemUiModel.selectedImageIndices] 只在 [compose] 里按这两者填出来——
 * 一份给 Adapter 渲染，一份给下载链路（[com.blitz.downloader.download.BatchDownloadCoordinator]
 * 靠 `isSelected` 筛选待下载项），这样 `download/` 无需任何改动。
 */
class ListDownloadViewModel(app: Application) : AndroidViewModel(app) {

    // -----------------------------------------------------------------------
    // 对外状态
    // -----------------------------------------------------------------------

    private val _uiState = MutableStateFlow(ListDownloadUiState())
    val uiState: StateFlow<ListDownloadUiState> = _uiState.asStateFlow()

    private val _cookieStatus = MutableStateFlow(CookieStatusUi())
    val cookieStatus: StateFlow<CookieStatusUi> = _cookieStatus.asStateFlow()

    /**
     * 一次性事件（导航、弹窗、Toast）。
     *
     * 与 [DownloadEvents] 保持同一套模型：`replay = 0`，不缓存历史。
     */
    private val _events = MutableSharedFlow<ListDownloadEvent>(
        replay = 0,
        extraBufferCapacity = 16,
    )
    val events: SharedFlow<ListDownloadEvent> = _events.asSharedFlow()

    // -----------------------------------------------------------------------
    // 内部状态
    // -----------------------------------------------------------------------

    /** 列表源数据。其中的 `isSelected` / `selectedImageIndices` 恒为默认值，不作数。 */
    private val items = mutableListOf<VideoItemUiModel>()

    /** 选中的作品 id —— 选中状态的唯一权威。 */
    private val selectedIds = linkedSetOf<String>()

    /**
     * 图集的部分选图结果（awemeId → 勾选下标）。
     *
     * **不在表里 = 全选**（对应 [VideoItemUiModel.selectedImageIndices] 的 `null`）。
     * 空集合不会存进来：一张都不选等于放弃这条，会连同 [selectedIds] 一起清掉。
     */
    private val imageSelections = mutableMapOf<String, Set<Int>>()

    private var hideDownloaded: Boolean = false
    private val recoveryRepo get() = getApplication<BlitzApp>().mediaRecovery
    private var recovery = ListRecoveryPanel()
    private var recoveryIndex: ListPageRecovery? = null
    private val recoveryWork = Mutex()
    private val flagRefresh = Mutex()
    private var preparation: Job? = null
    @Volatile private var recoveryGeneration = 0L
    private var matching: Job? = null
    private val loadedPages = mutableListOf<LoadedRecoveryPage>()
    private var backgroundPages: List<LoadedRecoveryPage>? = null
    private var nextLocalPage = 0
    private var sourceRevision = 0L
    private val browseListService get() = getApplication<BlitzApp>().browseListService

    internal val indexedRecovery by lazy {
        LikedRecoveryController(viewModelScope, recoveryRepo) { page, result ->
            emit(ListDownloadEvent.IndexMatchCompleted(page, result))
            if (result.added > 0) viewModelScope.launch { refreshAfterRecovery() }
        }
    }

    fun setRecoveryEnabled(enabled: Boolean) {
        if (enabled == recovery.enabled) return
        if (enabled) indexedRecovery.stop()
        backgroundPages = null
        cancelMatching()
        preparation?.cancel()
        preparation = null
        recoveryIndex = null
        recovery = ListRecoveryPanel(enabled = enabled)
        if (enabled) prepareRecovery() else publish()
    }

    /** 用户明确提交已经显示的分页。后来的响应只留在普通浏览缓存，等待下一次提交。 */
    fun matchBrowsedPages() {
        if (recovery.enabled || backgroundPages != null || nextLocalPage >= loadedPages.size) return
        backgroundPages = loadedPages.toList()
        if (recoveryIndex != null && recovery.ready) processLoadedPages() else prepareRecovery()
    }

    fun stopBackgroundMatch() {
        if (backgroundPages == null) return
        backgroundPages = null
        cancelMatching()
        preparation?.cancel()
        preparation = null
        recoveryIndex = null
        recovery = ListRecoveryPanel()
        publishRecoveryProgress()
    }

    private fun cancelMatching() {
        recoveryGeneration++
        matching?.cancel()
        matching = null
    }

    fun recoverySourceChanged(keepIndexOwner: String? = null) {
        indexedRecovery.clear(keepIndexOwner)
        sourceRevision++
        stopBackgroundMatch()
        loadedPages.clear()
        nextLocalPage = 0
        cancelMatching()
        recovery = ListRecoveryPanel(enabled = recovery.enabled, ready = recovery.ready, preparing = recovery.preparing,
            error = recovery.error.takeUnless { recovery.ready })
        publishRecoveryProgress()
    }

    // 换源或关闭后，等待旧任务释放本地扫描与写回资源。浏览协程不持有此锁。
    private suspend fun <T> localRecoveryIO(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        recoveryWork.withLock { block() }
    }

    fun prepareRecovery(tree: Uri? = null, rescan: Boolean = false) {
        if ((!recovery.enabled && backgroundPages == null) || preparation?.isActive == true) return
        cancelMatching()
        if (rescan && backgroundPages == null) nextLocalPage = 0
        recoveryIndex = null
        recovery = ListRecoveryPanel(enabled = recovery.enabled, preparing = true)
        publish()
        preparation = viewModelScope.launch {
            try {
                recoveryIndex = localRecoveryIO {
                    tree?.let(recoveryRepo.access::grant)
                    recoveryRepo.initialize()
                    recoveryRepo.access.list(RecoveryNames.root)
                    if (rescan || recoveryRepo.dao.lastCompleteScan() == null) recoveryRepo.scan()
                    val session = checkNotNull(recoveryRepo.dao.lastCompleteScan()).sessionId
                    ListPageRecovery.open(recoveryRepo, session)
                }
                recovery = recovery.copy(ready = true, preparing = false)
                publish()
                processLoadedPages()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                recovery = recovery.copy(preparing = false, error = e.message ?: "无法准备本地索引")
                publish()
            }
        }
    }

    fun retryRecoveryPage() {
        if (recovery.error == null || !recovery.ready) return
        recovery = recovery.copy(error = null)
        processLoadedPages()
    }

    /** 普通浏览提交固定批次；离线入口使用当前缓存。两种本地任务共用一个顺序写回器。 */
    private fun processLoadedPages() {
        val pages = backgroundPages ?: loadedPages.toList().takeIf { recovery.enabled } ?: return
        if (!recovery.ready || recovery.error != null || matching?.isActive == true) return
        val index = recoveryIndex ?: return
        if (nextLocalPage >= pages.size) return
        val generation = recoveryGeneration
        matching = viewModelScope.launch {
            val guard = { check(generation == recoveryGeneration) { "本次恢复已结束" } }
            try {
                val claims = localRecoveryIO { index.batchClaims(pages) }
                while (nextLocalPage < pages.size) {
                    val page = pages[nextLocalPage]
                    recovery = recovery.copy(page = nextLocalPage + 1, total = page.items.size,
                        processed = 0, writing = false, totals = null)
                    publishRecoveryProgress()
                    val totals = localRecoveryIO {
                        index.process(page, guard, claims) { count, writing ->
                            withContext(Dispatchers.Main) {
                                guard()
                                recovery = recovery.copy(processed = count, writing = writing)
                                publishRecoveryProgress()
                            }
                        }
                    }
                    guard()
                    nextLocalPage++
                    recovery = recovery.copy(totals = totals, writing = false)
                    publishRecoveryProgress()
                    emit(ListDownloadEvent.RecoveryPageCompleted(nextLocalPage, totals))
                    if (totals.added > 0) refreshAfterRecovery()
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == recoveryGeneration) {
                    recovery = recovery.copy(writing = false, error = e.message ?: "本页恢复失败")
                }
            } finally {
                if (generation == recoveryGeneration) {
                    matching = null
                    if (nextLocalPage >= pages.size) backgroundPages = null
                    publishRecoveryProgress()
                }
            }
        }
    }

    private suspend fun refreshAfterRecovery() {
        try {
            reapplyDownloadedFlags(readOnly = true)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { emit(ListDownloadEvent.ListLoadFailed("本页匹配已完成，下载标记刷新失败：${e.message.orEmpty()}")) }
    }

    /**
     * 是否处于「查看 TA 的 Post」模式。
     *
     * 放在 ViewModel 里而不是 Fragment：列表数据现在活过配置变更，若这个标志还留在视图层，
     * 转屏后会出现「列表还是作者的、界面却回到默认」的不一致。
     */
    private var authorPostsMode: Boolean = false

    private var listApiMode: ListApiMode = ListApiMode.None
    private var listSecUserId: String? = null
    private var listMixId: String? = null
    private var listCollectsId: String? = null

    /** 当前选中收藏夹的显示名称（[ListApiMode.CollectsVideo] 时有效），用于写入 DB。 */
    private var listCollectsName: String = ""
    private var listNextCursor: Long = 0L
    private var listHasMore: Boolean = false
    private var listLoadingMore: Boolean = false
    private var likedIndexOwnerSecUserId: String? = null
    private var likedIndexByCreateTime = false
    private var likedIndexOffset = 0
    private var likedIndexTotal = 0
    private var likedIndexHasMore = false
    private val likedSourcePositions = mutableMapOf<String, Long>()
    private var likedBrowseRestore: LikedBrowseRestore? = null
    private var restoreSequence = 0L
    private var anchorSaveJob: Job? = null
    private var likedBrowseSwitching = false

    /** 仅由真实视口上报，加载分页绝不能推进浏览锚点。写入串行化，避免旧位置后到。 */
    fun saveLikedBrowsePosition(id: String, offsetPx: Int) {
        val owner = likedIndexOwnerSecUserId ?: return
        if (likedBrowseRestore != null || likedBrowseSwitching) return
        val position = likedSourcePositions[id] ?: return
        val previous = anchorSaveJob
        // 最后一次后台/退出补存不能被 ViewModel 清理中断；仅包住短小的串行数据库写入。
        anchorSaveJob = viewModelScope.launch(kotlinx.coroutines.NonCancellable) {
            previous?.join()
            try {
                likedIndexRepo.updateAnchor(owner, id, position, offsetPx)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                emit(ListDownloadEvent.ListLoadFailed("浏览位置保存失败：${e.message}"))
            }
        }
    }

    fun completeLikedBrowseRestore(token: Long) {
        if (likedBrowseRestore?.token != token) return
        likedBrowseRestore = null
        publish()
    }

    private var status: ListStatus = ListStatus.Idle
    private var listLoadJob: Job? = null

    /** 登录态失效弹窗中「去登录」后待重试的加载动作；登录返回且已登录时自动执行。 */
    private var pendingRetryAfterLogin: (suspend () -> Unit)? = null

    /**
     * 是否正等待用户登录返回后自动重试。
     *
     * 放在 ViewModel 而非 Fragment：跳转 WebView 期间 Fragment 可能被系统回收，
     * 字段留在 Fragment 里会连同待重试动作一起丢失，自动重试就静默失效了。
     */
    private var awaitingLoginRetry: Boolean = false

    private val downloadedRepo: DownloadedVideoRepository
        get() = (getApplication<Application>() as BlitzApp).downloadedVideoRepository
    private val likedIndexRepo: LikedListIndexRepository
        get() = (getApplication<Application>() as BlitzApp).likedListIndexRepository

    init {
        viewModelScope.launch {
            recoveryRepo.dao.authorAliases().distinctUntilChanged().drop(1).collect {
                cancelMatching()
                preparation?.cancel()
                preparation = null
                backgroundPages = null
                recoveryIndex = null
                nextLocalPage = 0
                recovery = ListRecoveryPanel(enabled = recovery.enabled)
                if (recovery.enabled) prepareRecovery() else publishRecoveryProgress()
            }
        }
        // 下载服务写库成功后就地刷新列表（打角标 + 取消勾选）。
        // 收集放在 ViewModel 里：它比 Fragment 活得久，页面重建期间不会漏事件。
        // 但**不能**因此删掉 onScreenResumed 的整表回查——进程被杀的场景仍然存在。
        viewModelScope.launch {
            DownloadEvents.recorded.collect { ids -> markItemsDownloaded(ids) }
        }
        viewModelScope.launch {
            DownloadEvents.completed.collect {
                if (status is ListStatus.Enqueued) {
                    status = if (listApiMode != ListApiMode.None) loadedStatus() else ListStatus.Idle
                    publish()
                }
            }
        }
        refreshCookieStatus()
    }

    // -----------------------------------------------------------------------
    // 生命周期回调
    // -----------------------------------------------------------------------

    /**
     * Fragment `onResume` 时调用。
     *
     * 这里的整表回查是「已下载」标记的**兜底路径**，与 [DownloadEvents] 的就地标记分工不同：
     * ViewModel 的 `init` 收集代替不了它（ViewModel 不随 onResume 重建，进程被杀后事件也不会补发）。
     */
    fun onScreenResumed() {
        refreshCookieStatus()
        if (items.isNotEmpty()) {
            viewModelScope.launch { reapplyDownloadedFlags() }
        }
        if (!awaitingLoginRetry) return
        // 从登录页返回：先把 WebView 里的最新 Cookie 同步进来，再判断是否已登录。
        DouyinCookieSync.syncFromCookieManager()
        refreshCookieStatus()
        if (!DouyinCookieSync.cookieTokenSnapshot(DouyinApiClient.globalCookie).hasLoginSession) return
        awaitingLoginRetry = false
        val retry = pendingRetryAfterLogin
        pendingRetryAfterLogin = null
        if (retry != null) {
            listLoadJob?.cancel()
            listLoadJob = viewModelScope.launch { retry() }
        }
    }

    // -----------------------------------------------------------------------
    // Cookie
    // -----------------------------------------------------------------------

    private fun refreshCookieStatus() {
        val line = DouyinApiClient.globalCookie
        _cookieStatus.value = if (line.isNullOrBlank()) {
            CookieStatusUi()
        } else {
            CookieStatusUi(hasCookie = true, snapshot = DouyinCookieSync.cookieTokenSnapshot(line))
        }
    }

    /** 从系统 Cookie（含独立「抖音网页」WebView）合并到内存并持久化。 */
    fun syncCookieFromCookieManager() {
        val merged = DouyinCookieSync.syncFromCookieManager()
        refreshCookieStatus()
        val snap = DouyinCookieSync.cookieTokenSnapshot(DouyinApiClient.globalCookie)
        val result = when {
            merged == null && DouyinApiClient.globalCookie.isNullOrBlank() -> CookieSyncResult.EMPTY
            merged == null -> CookieSyncResult.WEB_EMPTY
            snap.hasLoginSession -> CookieSyncResult.OK_WITH_LOGIN
            else -> CookieSyncResult.OK_NO_LOGIN
        }
        emit(ListDownloadEvent.CookieSynced(result))
    }

    /** 应用剪贴板中粘贴的 Cookie 头；[text] 为空或非法时只回事件，不改状态。 */
    fun importPastedCookie(text: String?) {
        if (text.isNullOrBlank()) {
            emit(ListDownloadEvent.CookiePasted(CookiePasteResult.CLIPBOARD_EMPTY))
            return
        }
        val ok = DouyinCookieSync.applyPastedCookieHeader(text)
        if (ok) refreshCookieStatus()
        emit(
            ListDownloadEvent.CookiePasted(
                if (ok) CookiePasteResult.OK else CookiePasteResult.INVALID,
            ),
        )
    }

    // -----------------------------------------------------------------------
    // 选中状态
    // -----------------------------------------------------------------------

    fun toggleSelection(id: String) {
        if (likedIndexOwnerSecUserId != null && id !in selectedIds) {
            withFreshIndexedMedia(id) { toggleResolvedSelection(id) }
            return
        }
        toggleResolvedSelection(id)
    }

    private fun toggleResolvedSelection(id: String) {
        val item = items.firstOrNull { it.id == id } ?: return
        if (item.isDownloaded) return
        if (id in selectedIds) {
            // 取消勾选时顺手清掉子选择：下次再勾选回到「默认全选」，不残留上一次的选图
            selectedIds.remove(id)
            imageSelections.remove(id)
            publish()
            return
        }
        selectedIds.add(id)
        publish()
        // 勾选图集时弹出选图弹窗（默认全选）
        if (item.isPhoto && item.imageUrls.isNotEmpty()) {
            emit(
                ListDownloadEvent.ShowPhotoSelection(
                    id = id,
                    imageUrls = item.imageUrls,
                    imageVideoUrls = item.imageVideoUrls,
                    initialSelection = imageSelections[id],
                    editable = true,
                ),
            )
        }
    }

    /** 全选 / 取消全选当前列表中所有未下载项。 */
    fun toggleSelectAll() {
        if (items.isEmpty()) {
            emit(ListDownloadEvent.SelectAllRejected)
            return
        }
        val selectable = items.filter { !it.isDownloaded }
        if (selectable.isEmpty()) {
            emit(ListDownloadEvent.SelectAllRejected)
            return
        }
        val allSelected = selectable.all { it.id in selectedIds }
        if (allSelected) {
            selectable.forEach { selectedIds.remove(it.id); imageSelections.remove(it.id) }
        } else {
            selectable.forEach { selectedIds.add(it.id) }
        }
        publish()
    }

    /** 请求打开图集选图弹窗（预览入口用；[editable] 为 false 时纯看图，关闭不改动选中）。 */
    fun requestPhotoSelection(id: String, editable: Boolean) {
        val item = items.firstOrNull { it.id == id } ?: return
        if (item.imageUrls.isEmpty()) return
        emit(
            ListDownloadEvent.ShowPhotoSelection(
                id = id,
                imageUrls = item.imageUrls,
                imageVideoUrls = item.imageVideoUrls,
                initialSelection = imageSelections[id],
                editable = editable,
            ),
        )
    }

    /**
     * 选图弹窗关闭后回写：`null` = 全选，空集合 = 一张都没选（视为放弃这条，连勾选一起取消）。
     */
    fun applyPhotoSelection(id: String, result: Set<Int>?) {
        if (items.none { it.id == id }) return
        when {
            result == null -> {
                imageSelections.remove(id)
                selectedIds.add(id)
            }
            result.isEmpty() -> {
                imageSelections.remove(id)
                selectedIds.remove(id)
                emit(ListDownloadEvent.PhotoSelectionCleared)
            }
            else -> {
                imageSelections[id] = result
                selectedIds.add(id)
            }
        }
        publish()
    }

    fun setHideDownloaded(checked: Boolean) {
        if (hideDownloaded == checked) return
        hideDownloaded = checked
        if (listApiMode != ListApiMode.None) status = loadedStatus()
        publish()
        // 打开开关后当前页可能被过滤到没剩几条：列表撑不满屏 → 滚动分页不会触发 →
        // 看着像「什么都没加载出来」。这里主动续拉后面的页。
        if (checked && needsAutoFillMorePages()) {
            listLoadJob?.cancel()
            listLoadJob = viewModelScope.launch { fetchListPage(isFirstPage = false) }
        }
    }

    // -----------------------------------------------------------------------
    // 列表加载
    // -----------------------------------------------------------------------

    /**
     * 解析输入的 URL 并按 [kind] 决定加载哪个列表，或直接打开网页。
     *
     * @param rawUrl 地址栏原始输入（收藏夹模式下不使用）。
     */
    fun parseAndLoad(rawUrl: String?, kind: ListKindChoice) {
        if (recovery.enabled) return
        if (kind == ListKindChoice.CollectsFolder) {
            if (DouyinApiClient.globalCookie.isNullOrBlank()) {
                emit(ListDownloadEvent.NeedLoginForCollection)
                return
            }
            listLoadJob?.cancel()
            listLoadJob = viewModelScope.launch { runCollectsFolderPickFlow() }
            return
        }
        val raw = rawUrl?.trim()
        if (raw.isNullOrBlank()) {
            emit(ListDownloadEvent.UrlInputEmpty)
            return
        }
        listLoadJob?.cancel()
        listLoadJob = viewModelScope.launch {
            val parsed = DouyinUrlParser.parse(raw)
            when (parsed.kind) {
                DouyinPageKind.USER -> {
                    val sid = parsed.secUserId?.takeIf { it.isNotBlank() }
                    if (sid == null) {
                        emit(ListDownloadEvent.NeedUserOrMix)
                        return@launch
                    }
                    when (kind) {
                        ListKindChoice.Like -> {
                            resetListBatchState(ListApiMode.UserLike, secUserId = sid, mixId = null)
                            fetchListPage(isFirstPage = true)
                        }
                        ListKindChoice.Collection -> {
                            if (DouyinApiClient.globalCookie.isNullOrBlank()) {
                                emit(ListDownloadEvent.NeedLoginForCollection)
                                return@launch
                            }
                            resetListBatchState(ListApiMode.UserCollection, secUserId = null, mixId = null)
                            fetchListPage(isFirstPage = true)
                        }
                        else -> {
                            resetListBatchState(ListApiMode.UserPost, secUserId = sid, mixId = null)
                            fetchListPage(isFirstPage = true)
                        }
                    }
                }
                DouyinPageKind.MIX -> {
                    val mid = parsed.mixId?.takeIf { it.isNotBlank() }
                    if (mid == null) {
                        emit(ListDownloadEvent.NeedUserOrMix)
                        return@launch
                    }
                    resetListBatchState(ListApiMode.MixAweme, secUserId = null, mixId = mid)
                    fetchListPage(isFirstPage = true)
                }
                DouyinPageKind.VIDEO -> {
                    resetListBatchState(ListApiMode.None, null, null)
                    emit(ListDownloadEvent.OpenBrowser(raw))
                }
                DouyinPageKind.SHORT_UNRESOLVED -> emit(ListDownloadEvent.ShortLinkUnresolved)
                DouyinPageKind.UNKNOWN -> {
                    resetListBatchState(ListApiMode.None, null, null)
                    emit(ListDownloadEvent.OpenedAsPlainUrl(raw))
                }
            }
        }
    }

    fun loadNextListPage() {
        if (recovery.enabled) return
        if (likedIndexOwnerSecUserId != null) {
            // 本地缓存耗尽但服务端 cursor 尚可续拉时，也必须进入 loadLikedIndexPage。
            if (!canLoadMore()) return
            listLoadJob?.cancel()
            listLoadJob = viewModelScope.launch {
                try {
                    loadLikedIndexPage(reset = false)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    likedIndexHasMore = false
                    status = ListStatus.Error(e.message)
                    emit(ListDownloadEvent.ListLoadFailed(e.message))
                } finally {
                    publish()
                }
            }
            return
        }
        if (!canLoadMore()) return
        listLoadJob?.cancel()
        listLoadJob = viewModelScope.launch { fetchListPage(isFirstPage = false) }
    }

    /** 滚动分页的前置判定：Fragment 的滚动监听里先问这个，避免每次滚动都进协程。 */
    fun canLoadMore(): Boolean =
        if (recovery.enabled) false
        else if (likedIndexOwnerSecUserId != null) !likedBrowseSwitching && likedBrowseRestore == null && !listLoadingMore && (likedIndexOffset < likedIndexTotal || likedIndexHasMore)
        else listApiMode != ListApiMode.None && !listLoadingMore && listHasMore

    /** 一个入口完成首次加载或恢复；只有显式重置才清除已有记录。 */
    fun continueLikedBrowse(rawUrl: String?, reset: Boolean = false) {
        if (recovery.enabled) setRecoveryEnabled(false)
        if (reset) indexedRecovery.clear()
        val raw = rawUrl?.trim().orEmpty()
        if (raw.isBlank()) { emit(ListDownloadEvent.UrlInputEmpty); return }
        listLoadJob?.cancel()
        listLoadJob = viewModelScope.launch {
            likedBrowseSwitching = true
            try {
                anchorSaveJob?.join()
                val owner = DouyinUrlParser.parse(raw).secUserId
                if (owner.isNullOrBlank()) { emit(ListDownloadEvent.NeedUserOrMix); return@launch }
                authorPostsMode = false
                likedIndexByCreateTime = false
                val coordinator = LikedListIndexCoordinator(likedIndexRepo)
                val existing = if (reset) null else coordinator.prepareForBrowsing(owner)
                val session = existing ?: coordinator.start(owner, Int.MAX_VALUE, replace = reset)
                showLikedIndex(owner, session.indexedCount)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                status = ListStatus.Error(e.message)
                publish()
                emit(ListDownloadEvent.ListLoadFailed(e.message))
            } finally {
                likedBrowseSwitching = false
                publish()
            }
        }
    }

    private suspend fun showLikedIndex(owner: String, count: Int) {
        anchorSaveJob?.join()
        val session = likedIndexRepo.session(owner) ?: return
        val anchorIndex = likedIndexRepo.anchorIndex(owner, session).coerceAtMost((count - 1).coerceAtLeast(0))
        resetListBatchState(ListApiMode.UserLike, owner, null, keepIndexOwner = owner)
        likedIndexOffset = com.blitz.downloader.data.LikedBrowsePosition.windowStart(anchorIndex)
        likedIndexOwnerSecUserId = owner // reset only clears transient UI state; index identity remains explicit.
        likedIndexTotal = count
        likedIndexHasMore = session.state == LikedListIndexSessionState.RUNNING
        likedBrowseRestore = LikedBrowseRestore(++restoreSequence, session.anchorAwemeId,
            session.anchorSourcePosition, session.anchorOffsetPx ?: 0)
        loadLikedIndexPage(reset = false)
        publish()
    }

    private suspend fun loadLikedIndexPage(reset: Boolean, autoFillDepth: Int = 0) {
        val owner = likedIndexOwnerSecUserId ?: return
        if (listLoadingMore) return
        listLoadingMore = true
        var shouldAutoFill = false
        try {
            status = ListStatus.Loading; publish()
            if (!reset && com.blitz.downloader.data.LikedBrowsePosition.needsRemote(likedIndexOffset, likedIndexTotal, likedIndexHasMore)) {
                val progressed = LikedListIndexCoordinator(likedIndexRepo).resume(owner)
                likedIndexTotal = progressed.indexedCount
                likedIndexHasMore = progressed.state == LikedListIndexSessionState.RUNNING
            }
            val page = if (likedIndexByCreateTime) likedIndexRepo.createTimeOrder(owner, INDEX_UI_PAGE_SIZE, if (reset) 0 else likedIndexOffset)
            else likedIndexRepo.sourceOrder(owner, INDEX_UI_PAGE_SIZE, if (reset) 0 else likedIndexOffset)
            val mapped = page.map(::indexItemToUi)
            if (reset) { items.clear(); selectedIds.clear(); imageSelections.clear(); likedIndexOffset = 0 }
            items.addAll(mapped)
            page.forEach { likedSourcePositions[it.awemeId] = it.sourcePosition }
            likedIndexOffset += mapped.size
            reapplyDownloadedFlags()
            val session = likedIndexRepo.session(owner)
            status = ListStatus.Indexed(session?.state.orEmpty(), items.size, likedIndexTotal, likedIndexByCreateTime)
            publish()
            // 恢复点通常贴近已缓存尾部（例如第 98 条后只剩 2 条）。此时 NestedScrollView
            // 没有滚动距离，底部监听不会触发；自动补到约一屏，且仅在缓存耗尽后才续拉远端 cursor。
            shouldAutoFill = visibleItems().size < AUTO_FILL_MIN_VISIBLE &&
                (likedIndexOffset < likedIndexTotal || likedIndexHasMore)
        } finally { listLoadingMore = false }
        if (shouldAutoFill && autoFillDepth < AUTO_FILL_MAX_PAGES) {
            loadLikedIndexPage(reset = false, autoFillDepth = autoFillDepth + 1)
        }
    }

    private fun indexItemToUi(item: LikedListIndexItemEntity) =
        com.blitz.downloader.data.LikedIndexMedia.restore(item)

    private suspend fun runCollectsFolderPickFlow() {
        if (recovery.enabled) return
        status = ListStatus.CollectsLoading
        publish()
        val folders = DouyinListApi.fetchAllCollectsFolders(browseListService).getOrElse { e ->
            handleListLoadError(e) { runCollectsFolderPickFlow() }
            return
        }
        if (recovery.enabled) {
            status = ListStatus.Idle
            publish()
            return
        }
        if (folders.isEmpty()) {
            status = ListStatus.CollectsEmpty
            publish()
            emit(ListDownloadEvent.CollectsFolderEmpty)
            return
        }
        emit(ListDownloadEvent.ShowCollectsFolderPicker(folders))
    }

    /** 用户在收藏夹选择弹窗里选定某个收藏夹。 */
    fun onCollectsFolderPicked(folder: DouyinCollectsFolderRow) {
        if (recovery.enabled) return
        resetListBatchState(
            ListApiMode.CollectsVideo,
            secUserId = null,
            mixId = null,
            collectsId = folder.id,
        )
        listCollectsName = folder.name.ifBlank { folder.id }
        listLoadJob?.cancel()
        listLoadJob = viewModelScope.launch { fetchListPage(isFirstPage = true) }
    }

    private fun resetListBatchState(
        mode: ListApiMode,
        secUserId: String?,
        mixId: String?,
        collectsId: String? = null,
        keepIndexOwner: String? = null,
    ) {
        recoverySourceChanged(keepIndexOwner)
        listApiMode = mode
        listSecUserId = secUserId
        listMixId = mixId
        listCollectsId = collectsId
        listCollectsName = ""
        likedIndexOwnerSecUserId = null
        likedSourcePositions.clear()
        likedBrowseRestore = null
        listNextCursor = 0L
        listHasMore = false
        items.clear()
        selectedIds.clear()
        imageSelections.clear()
        if (mode == ListApiMode.None) status = ListStatus.Idle
        publish()
    }

    /**
     * 拉取列表页。开启「隐藏已下载」时，一页里可能整页都是已下载项，过滤后可见项为 0 —— 此时
     * 列表撑不满一屏，滚动分页永远不会被触发，页面看上去就是「加载了但什么都没有」。
     * 这里在单页加载完成后自动续拉，直到可见项够撑起一屏、没有更多数据，或达到 [AUTO_FILL_MAX_PAGES] 上限。
     */
    private suspend fun fetchListPage(isFirstPage: Boolean) {
        if (!fetchListPageOnce(isFirstPage)) return
        var extraPages = 0
        while (needsAutoFillMorePages() && extraPages < AUTO_FILL_MAX_PAGES) {
            extraPages++
            if (!fetchListPageOnce(isFirstPage = false)) return
        }
    }

    /** 隐藏已下载后可见项不足一屏且还有下一页时，需要自动多拉几页。 */
    private fun needsAutoFillMorePages(): Boolean =
        !recovery.enabled && hideDownloaded &&
            listApiMode != ListApiMode.None &&
            listHasMore &&
            visibleItems().size < AUTO_FILL_MIN_VISIBLE

    /** 拉取单页；返回 false 表示未加载（重入/参数缺失）或加载失败，调用方不应继续续拉。 */
    private suspend fun fetchListPageOnce(isFirstPage: Boolean): Boolean {
        if (recovery.enabled || listLoadingMore) return false
        listLoadingMore = true
        var ok = false
        try {
            status = ListStatus.Loading
            publish()
            val snapshotRevision = sourceRevision
            val eligible = listApiMode == ListApiMode.UserPost || listApiMode == ListApiMode.UserLike || listApiMode == ListApiMode.UserCollection ||
                listApiMode == ListApiMode.CollectsVideo
            val scope = if (eligible) recoveryRepo.scope() else ""
            val source = listOfNotNull(listApiMode.name, listCollectsId ?: listSecUserId).joinToString("/") + " · " + cursorFor(isFirstPage)
            val listSource = RecoveryListSource(listSourceTypeForCurrentMode(), listCollectsId.orEmpty(), listCollectsName)
            val result = when (listApiMode) {
                ListApiMode.UserPost -> {
                    val sid = listSecUserId ?: return false
                    getApplication<BlitzApp>().browseAuthorPosts(sid, cursorFor(isFirstPage))
                }
                ListApiMode.UserLike -> {
                    val sid = listSecUserId ?: return false
                    DouyinListApi.fetchUserLikePage(
                        service = browseListService,
                        secUserId = sid,
                        maxCursor = cursorFor(isFirstPage),
                    )
                }
                ListApiMode.UserCollection ->
                    DouyinListApi.fetchUserCollectionPage(cursor = cursorFor(isFirstPage), service = browseListService)
                ListApiMode.MixAweme -> {
                    val mid = listMixId ?: return false
                    DouyinListApi.fetchMixAwemePage(mixId = mid, cursor = cursorFor(isFirstPage))
                }
                ListApiMode.CollectsVideo -> {
                    val cid = listCollectsId ?: return false
                    DouyinListApi.fetchCollectsVideoPage(
                        collectsId = cid,
                        service = browseListService,
                        cursor = cursorFor(isFirstPage),
                    )
                }
                ListApiMode.None -> return false
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val preferredResolution = AppSettings.getVideoQualityPreference(getApplication()).targetResolution
            result.fold(
                onSuccess = { page ->
                    val merged = if (isFirstPage) {
                        AwemeMapper.toGridItems(page.items, preferredResolution)
                    } else {
                        mergeGridWithNewAweme(items, page.items, preferredResolution)
                    }
                    items.clear()
                    items.addAll(merged)
                    listNextCursor = page.nextCursor
                    listHasMore = page.hasMore
                    reapplyDownloadedFlags()
                    status = loadedStatus()
                    publish()
                    if (eligible && snapshotRevision == sourceRevision) {
                        loadedPages += LoadedRecoveryPage.capture(page.items, source, scope, listSource)
                        publishRecoveryProgress()
                        if (recovery.enabled) processLoadedPages()
                    }
                    ok = true
                },
                onFailure = { e ->
                    handleListLoadError(e) { fetchListPage(isFirstPage) }
                },
            )
        } finally {
            listLoadingMore = false
            publish()
        }
        return ok
    }

    private fun cursorFor(isFirstPage: Boolean): Long = if (isFirstPage) 0L else listNextCursor

    private fun mergeGridWithNewAweme(
        existing: List<VideoItemUiModel>,
        newItems: List<AwemeItem>,
        preferredResolution: Int?,
    ): List<VideoItemUiModel> {
        val existingIds = existing.map { it.id }.toSet()
        val newUi = AwemeMapper.toGridItems(newItems, preferredResolution).filter { it.id !in existingIds }
        return existing + newUi
    }

    /**
     * 列表加载失败统一处理：登录态失效（[DouyinAuthException]）弹「重新登录 / 同步 Cookie」引导，
     * 其余错误照旧提示。[retry] 为该次加载动作，登录/同步后可自动重试。
     */
    private fun handleListLoadError(e: Throwable, retry: (suspend () -> Unit)?) {
        status = ListStatus.Error(e.message)
        publish()
        if (e is DouyinAuthException) {
            pendingRetryAfterLogin = retry
            emit(ListDownloadEvent.ShowSessionExpiredDialog(e.message))
        } else {
            emit(ListDownloadEvent.ListLoadFailed(e.message))
        }
    }

    /** 失效弹窗里选了「去登录」：记住待重试动作，跳 WebView，回到本页时由 [onScreenResumed] 续跑。 */
    fun onSessionExpiredLoginChosen() {
        awaitingLoginRetry = true
        emit(ListDownloadEvent.OpenBrowserForLogin)
    }

    /** 失效弹窗里选了「同步 Cookie」：同步后若已登录就地重试。 */
    fun onSessionExpiredSyncChosen() {
        syncCookieFromCookieManager()
        if (!DouyinCookieSync.cookieTokenSnapshot(DouyinApiClient.globalCookie).hasLoginSession) return
        val retry = pendingRetryAfterLogin ?: return
        pendingRetryAfterLogin = null
        listLoadJob?.cancel()
        listLoadJob = viewModelScope.launch { retry() }
    }

    /** 失效弹窗被取消：丢弃待重试动作，避免下次登录返回时跑一个用户已经放弃的加载。 */
    fun onSessionExpiredDismissed() {
        pendingRetryAfterLogin = null
        awaitingLoginRetry = false
    }

    // -----------------------------------------------------------------------
    // 已下载标记
    // -----------------------------------------------------------------------

    private suspend fun reapplyDownloadedFlags(readOnly: Boolean = false) = flagRefresh.withLock {
        if (items.isEmpty()) return@withLock
        val ids = items.map { it.id }.toSet()
        val downloaded = withContext(Dispatchers.IO) {
            downloadedRepo.getDownloadedAwemeIdSet(ids.toList())
        }
        val likedDownloadedIds = items.filter { it.id in downloaded && it.userDigged == 1 }.map { it.id }
        if (!readOnly && !recovery.enabled && likedDownloadedIds.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                downloadedRepo.ensureLikeRelationForAwemeIds(likedDownloadedIds)
            }
        }
        for (i in items.indices) {
            val v = items[i]
            if (v.id !in ids) continue
            val isDl = v.id in downloaded
            if (v.isDownloaded != isDl) items[i] = v.copy(isDownloaded = isDl)
            if (isDl) {
                selectedIds.remove(v.id)
                imageSelections.remove(v.id)
            }
        }
        if (status is ListStatus.Loaded) status = loadedStatus()
        publish()
    }

    /**
     * 把刚下载完成的作品在当前列表里标记为已下载并取消勾选。
     * 与当前列表没有交集（页面期间已经换成别的接口数据）时直接返回，不做任何刷新。
     */
    private fun markItemsDownloaded(awemeIds: Set<String>) {
        if (items.isEmpty() || awemeIds.isEmpty()) return
        var changed = false
        for (i in items.indices) {
            val v = items[i]
            if (v.id !in awemeIds) continue
            if (!v.isDownloaded) {
                items[i] = v.copy(isDownloaded = true)
                changed = true
            }
            if (selectedIds.remove(v.id)) changed = true
            imageSelections.remove(v.id)
        }
        if (!changed) return
        if (listApiMode != ListApiMode.None) status = loadedStatus()
        publish()
        // 隐藏已下载时刚下完的项会立刻消失，可见项可能不够一屏 —— 沿用与加载时相同的续拉策略。
        if (needsAutoFillMorePages()) {
            listLoadJob?.cancel()
            listLoadJob = viewModelScope.launch { fetchListPage(isFirstPage = false) }
        }
    }

    // -----------------------------------------------------------------------
    // 批量下载
    // -----------------------------------------------------------------------

    /**
     * 提交批量下载：预先算好每项的入库元数据，交给 [DownloadService] 在前台服务里执行。
     * 下载与写库都在服务内完成，离开本页 / 应用退到后台也不会中断，进度见通知栏。
     */
    fun startBatchDownload() {
        if (likedIndexOwnerSecUserId != null) {
            startIndexedBatchDownload()
            return
        }
        val selected = items.filter { it.id in selectedIds }.map(::compose)
        if (selected.isEmpty()) {
            emit(ListDownloadEvent.NothingSelected)
            return
        }
        // 图集按用户在选图弹窗里的勾选结果算（downloadImageUrls），没选图的图集不算可下载
        val downloadable = selected.filter {
            !it.downloadUrl.isNullOrBlank() || it.downloadImageUrls.isNotEmpty()
        }
        if (downloadable.isEmpty()) {
            emit(ListDownloadEvent.NoPlayUrl)
            return
        }

        // Android 13+：通知权限用于展示前台进度，缺失也不阻断下载（服务照常运行）。
        emit(ListDownloadEvent.RequestNotificationPermission)

        val sourceType = listSourceTypeForCurrentMode()
        val isCollects = listApiMode == ListApiMode.CollectsVideo
        val folderName = if (isCollects) listCollectsName else ""
        val folderId = if (isCollects) listCollectsId.orEmpty() else ""
        val ownerSecUserId = when (listApiMode) {
            ListApiMode.UserPost -> listSecUserId.orEmpty()
            else -> AppConfig.MY_SEC_USER_ID
        }
        val metas = downloadable.associate { item ->
            val userRelation = DownloadedVideoRepository.listUserRelation(sourceType, item.userDigged, item.collectStat, folderName)
            item.id to DownloadRecordMeta(
                downloadType = sourceType,
                userName = item.authorNickname,
                mediaType = if (item.isPhoto) DownloadMediaType.IMAGE else DownloadMediaType.VIDEO,
                createTime = item.createTime,
                desc = item.descRaw,
                collectionType = folderName,
                collectId = folderId,
                videoAuthorSecUserId = item.authorSecUserId,
                sourceOwnerSecUserId = ownerSecUserId,
                userRelation = userRelation,
                diggCount = item.diggCount,
                collectCount = item.collectCount,
                linkCollectFolderTag = isCollects,
                hasLivePhoto = item.hasLivePhoto,
            )
        }

        DownloadService.start(
            getApplication<Application>().applicationContext,
            DownloadJob(items = downloadable, metas = metas),
        )
        status = ListStatus.Enqueued(downloadable.size)
        publish()
        emit(ListDownloadEvent.BatchDownloadEnqueued(downloadable.size))
    }

    /** 索引条目没有 URL；仅在用户实际下载时逐项重新解析详情，拒绝使用陈旧持久化数据。 */
    private fun startIndexedBatchDownload() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) { emit(ListDownloadEvent.NothingSelected); return }
        viewModelScope.launch {
            status = ListStatus.Loading; publish()
            val quality = AppSettings.getVideoQualityPreference(getApplication()).targetResolution
            val fresh = withContext(Dispatchers.IO) {
                ids.mapNotNull { DouyinParser().fetchVideoDetail(it)?.let { aweme ->
                    AwemeMapper.toGridItemOrNull(aweme, quality)?.takeIf { item -> item.id == it }
                        ?.copy(isSelected = true, selectedImageIndices = imageSelections[it])
                } }
            }
            if (fresh.isEmpty()) { emit(ListDownloadEvent.NoPlayUrl); status = loadedStatus(); publish(); return@launch }
            submitDownload(fresh)
        }
    }

    private fun submitDownload(downloadable: List<VideoItemUiModel>) {
        emit(ListDownloadEvent.RequestNotificationPermission)
        val owner = likedIndexOwnerSecUserId ?: listSecUserId.orEmpty()
        val metas = downloadable.associate { item -> item.id to DownloadRecordMeta(
            downloadType = DownloadSourceType.LIKE, userName = item.authorNickname,
            mediaType = if (item.isPhoto) DownloadMediaType.IMAGE else DownloadMediaType.VIDEO,
            createTime = item.createTime, desc = item.descRaw, collectionType = "", collectId = "",
            videoAuthorSecUserId = item.authorSecUserId,
            sourceOwnerSecUserId = owner, userRelation = DownloadedVideoRepository.buildUserRelationFromLike(item.collectStat),
            diggCount = item.diggCount, collectCount = item.collectCount, linkCollectFolderTag = false,
            hasLivePhoto = item.hasLivePhoto,
        ) }
        DownloadService.start(getApplication<Application>().applicationContext, DownloadJob(items = downloadable, metas = metas))
        status = ListStatus.Enqueued(downloadable.size); publish(); emit(ListDownloadEvent.BatchDownloadEnqueued(downloadable.size))
    }

    private fun listSourceTypeForCurrentMode(): String = when (listApiMode) {
        ListApiMode.UserPost -> DownloadSourceType.POST
        ListApiMode.UserLike -> DownloadSourceType.LIKE
        ListApiMode.UserCollection -> DownloadSourceType.COLLECT
        ListApiMode.MixAweme -> DownloadSourceType.MIX
        ListApiMode.CollectsVideo -> DownloadSourceType.COLLECTS
        ListApiMode.None -> DownloadSourceType.POST
    }

    // -----------------------------------------------------------------------
    // 「查看 TA 的 Post」与预览
    // -----------------------------------------------------------------------

    fun onAuthorPostsClicked(id: String) {
        val item = items.firstOrNull { it.id == id } ?: return
        val secUid = item.authorSecUserId.takeIf { it.isNotBlank() }
        if (secUid == null) {
            emit(ListDownloadEvent.AuthorIdMissing)
            return
        }
        markAuthorPostsMode(item.authorNickname)
        emit(
            ListDownloadEvent.EnterAuthorPostsMode(
                authorUrl = authorPostsUrl(secUid),
                nickname = item.authorNickname,
            ),
        )
    }

    /**
     * 置「查看 TA 的 Post」模式的状态。
     *
     * 两个入口共用：
     * - 列表页内部的 [onAuthorPostsClicked]，随后 emit [ListDownloadEvent.EnterAuthorPostsMode]
     *   驱动视图；
     * - 管理页跳转过来的外部入口，由 Fragment 消费 [com.blitz.downloader.viewmodel.ShellNavViewModel]
     *   的请求后**直接调用本方法**。
     *
     * 外部入口**不能**复用那个一次性事件：[events] 是 `replay = 0` 的 SharedFlow，
     * Fragment 刚创建时若 events 收集器还没建立订阅，emit 会被直接丢弃、跳转静默失效，
     * 而收集器的建立顺序取决于 `launch` 调度，靠排序规避太脆。
     */
    fun markAuthorPostsMode(nickname: String) {
        authorPostsMode = true
        status = ListStatus.AuthorPostsMode(nickname)
        publish()
    }

    fun exitAuthorPostsMode() {
        authorPostsMode = false
        resetListBatchState(ListApiMode.None, null, null)
    }

    /**
     * 预览某一项。
     * - 图集：打开选图弹窗（已勾选且未下载时可改选图，否则纯预览）。
     * - 视频：把列表中所有可预览的视频一并交给播放页，支持上下滑动切换。
     */
    fun onPreviewClicked(id: String) {
        if (likedIndexOwnerSecUserId != null) {
            withFreshIndexedMedia(id) { previewResolvedItem(id) }
            return
        }
        previewResolvedItem(id)
    }

    private val indexedMediaRequests = mutableSetOf<String>()

    /** 旧缓存可能缺少图集或类型错误，点击时按详情修复，再分派图集/视频预览。 */
    private fun withFreshIndexedMedia(id: String, action: () -> Unit) {
        val owner = likedIndexOwnerSecUserId ?: return
        val original = items.firstOrNull { it.id == id } ?: return
        if (!indexedMediaRequests.add(id)) return
        viewModelScope.launch {
            try {
                val quality = AppSettings.getVideoQualityPreference(getApplication()).targetResolution
                val detail = DouyinParser().fetchVideoDetail(id)
                val fresh = detail?.let { AwemeMapper.toGridItemOrNull(it, quality) }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (fresh == null || fresh.id != id ||
                    (if (fresh.isPhoto) fresh.imageUrls.isEmpty() else fresh.downloadUrl.isNullOrBlank())) {
                    emit(ListDownloadEvent.ListLoadFailed("无法获取作品详情，请检查登录状态或稍后重试"))
                    return@launch
                }
                // 请求期间切换来源或重建列表时，不向新列表写入旧请求结果。
                if (likedIndexOwnerSecUserId != owner || items.none { it === original }) return@launch
                likedIndexRepo.updateMedia(owner, fresh)
                if (likedIndexOwnerSecUserId != owner) return@launch
                val index = items.indexOfFirst { it === original }
                if (index < 0) return@launch
                items[index] = fresh.copy(isDownloaded = original.isDownloaded)
                publish()
                action()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                emit(ListDownloadEvent.ListLoadFailed("更新作品媒体信息失败，请稍后重试"))
            } finally {
                indexedMediaRequests.remove(id)
            }
        }
    }

    private fun previewResolvedItem(id: String) {
        val item = items.firstOrNull { it.id == id } ?: return
        if (item.isPhoto) {
            if (item.imageUrls.isEmpty()) {
                emit(ListDownloadEvent.NoPlayUrl)
                return
            }
            requestPhotoSelection(id, editable = id in selectedIds && !item.isDownloaded)
            return
        }
        val previewable = items.filter { !it.isPhoto && !it.downloadUrl.isNullOrBlank() }
        val position = previewable.indexOfFirst { it.id == id }
        if (position < 0 || item.downloadUrl.isNullOrBlank()) {
            emit(ListDownloadEvent.NoPreviewUrl)
            return
        }
        emit(
            ListDownloadEvent.OpenVideoPreview(
                urls = previewable.map { it.downloadUrl!! },
                nicknames = previewable.map { it.authorNickname },
                descriptions = previewable.map { it.descRaw.take(PREVIEW_SUBTITLE_MAX) },
                position = position,
            ),
        )
    }

    // -----------------------------------------------------------------------
    // 状态合成
    // -----------------------------------------------------------------------

    /** 按 [selectedIds] / [imageSelections] 把选中状态填进模型，供渲染与下载链路使用。 */
    private fun compose(item: VideoItemUiModel): VideoItemUiModel = item.copy(
        isSelected = item.id in selectedIds,
        selectedImageIndices = imageSelections[item.id],
    )

    /** 提交给 Adapter 展示的列表：按「隐藏已下载」开关过滤，源数据 [items] 不变。 */
    private fun visibleItems(): List<VideoItemUiModel> =
        items.filter { !hideDownloaded || !it.isDownloaded }.map(::compose)

    private fun loadedStatus(): ListStatus = ListStatus.Loaded(
        total = items.size,
        hasMore = listHasMore,
        hidden = if (hideDownloaded) items.count { it.isDownloaded } else 0,
    )

    private fun recoveryPanel() = recovery.copy(
        cachedPages = backgroundPages?.size ?: loadedPages.size,
        backgroundActive = backgroundPages != null,
        availablePages = if (recovery.enabled || backgroundPages != null) 0 else loadedPages.size - nextLocalPage,
        canRetry = recovery.ready && recovery.error != null && matching?.isActive != true,
    )

    private fun publishRecoveryProgress() {
        _uiState.value = _uiState.value.copy(recovery = recoveryPanel())
    }

    private fun publish() {
        val visible = visibleItems()
        val selectedCount = items.count { it.id in selectedIds }
        _uiState.value = ListDownloadUiState(
            visibleItems = visible,
            totalCount = items.size,
            indexedTotalCount = likedIndexTotal.takeIf { likedIndexOwnerSecUserId != null },
            likedBrowseRestore = likedBrowseRestore?.takeIf { !listLoadingMore }?.let { request ->
                if (visible.any { it.id == request.awemeId }) request
                else request.copy(awemeId = com.blitz.downloader.data.LikedBrowsePosition.visibleAnchor(
                    visible.map { it.id }, likedSourcePositions, request.sourcePosition), offsetPx = 0)
            },
            selectedCount = selectedCount,
            hiddenCount = if (hideDownloaded) items.count { it.isDownloaded } else 0,
            hideDownloaded = hideDownloaded,
            recovery = recoveryPanel(),
            isAuthorPostsMode = authorPostsMode,
            isUserPostMode = listApiMode == ListApiMode.UserPost,
            canDownload = selectedCount > 0,
            status = status,
        )
    }

    private fun emit(event: ListDownloadEvent) {
        _events.tryEmit(event)
    }

    companion object {
        /** 「隐藏已下载」时，可见项少于这个数就自动续拉下一页（3 列网格约一屏）。 */
        private const val AUTO_FILL_MIN_VISIBLE = 9

        /** 单次加载最多为「隐藏已下载」自动续拉的额外页数，防止整个列表都已下载时无限翻页。 */
        private const val AUTO_FILL_MAX_PAGES = 5

        /** 传给播放页的副标题最长字数。 */
        private const val PREVIEW_SUBTITLE_MAX = 60
        private const val INDEX_UI_PAGE_SIZE = 60

        /**
         * 作者主页 URL。两个入口共用同一份拼接，改这里即可同时影响列表内跳转与管理页跳转。
         *
         * `from_tab_name=main` 与抖音 PC 站真实跳转参数保持一致。
         */
        fun authorPostsUrl(secUserId: String): String =
            "https://www.douyin.com/user/$secUserId?from_tab_name=main"
    }
}

/** 当前列表走的是哪个接口。 */
enum class ListApiMode { None, UserPost, UserLike, UserCollection, CollectsVideo, MixAweme }

/** 界面上「下载哪个列表」的选择（对应 RadioGroup，避免把 `R.id` 传进 ViewModel）。 */
enum class ListKindChoice { Post, Like, Collection, CollectsFolder }

/** 状态栏文案的结构化表示；具体字符串由 Fragment 用 `R.string` 渲染。 */
sealed interface ListStatus {
    data object Idle : ListStatus
    data object Loading : ListStatus
    data class Loaded(val total: Int, val hasMore: Boolean, val hidden: Int) : ListStatus
    data class Error(val message: String?) : ListStatus
    data class AuthorPostsMode(val nickname: String) : ListStatus
    data object CollectsLoading : ListStatus
    data object CollectsEmpty : ListStatus
    data class Enqueued(val count: Int) : ListStatus
    data class Indexing(val current: Int, val limit: Int) : ListStatus
    data class Indexed(val sessionState: String, val visible: Int, val total: Int, val byCreateTime: Boolean) : ListStatus
}

data class LikedBrowseRestore(val token: Long, val awemeId: String?, val sourcePosition: Long?, val offsetPx: Int)

data class ListRecoveryPanel(
    val enabled: Boolean = false,
    val preparing: Boolean = false,
    val ready: Boolean = false,
    val page: Int = 0,
    val total: Int = 0,
    val processed: Int = 0,
    val writing: Boolean = false,
    val totals: RecoveryPageTotals? = null,
    val error: String? = null,
    val canRetry: Boolean = false,
    val cachedPages: Int = 0,
    val backgroundActive: Boolean = false,
    val availablePages: Int = 0,
) {
    val visible get() = enabled || backgroundActive || availablePages > 0 || totals != null
}

data class ListDownloadUiState(
    val recovery: ListRecoveryPanel = ListRecoveryPanel(),
    val likedBrowseRestore: LikedBrowseRestore? = null,
    val visibleItems: List<VideoItemUiModel> = emptyList(),
    val totalCount: Int = 0,
    /** 当前来源累计去重缓存数，包含历史浏览及本次新加载；普通列表为 null。 */
    val indexedTotalCount: Int? = null,
    val selectedCount: Int = 0,
    val hiddenCount: Int = 0,
    val hideDownloaded: Boolean = false,
    /** 「查看 TA 的 Post」模式：锁定 Post 选项、显示返回按钮。 */
    val isAuthorPostsMode: Boolean = false,
    val isUserPostMode: Boolean = false,
    val canDownload: Boolean = false,
    val status: ListStatus = ListStatus.Idle,
)

data class CookieStatusUi(
    val hasCookie: Boolean = false,
    val snapshot: DouyinCookieSync.CookieTokenSnapshot? = null,
)

enum class CookieSyncResult { EMPTY, WEB_EMPTY, OK_WITH_LOGIN, OK_NO_LOGIN }

enum class CookiePasteResult { CLIPBOARD_EMPTY, OK, INVALID }

/** ViewModel 主动发起的一次性事件（导航 / 弹窗 / 提示）。 */
sealed interface ListDownloadEvent {
    data class IndexMatchCompleted(val page: Int, val result: com.blitz.downloader.data.IndexMatchProgress) : ListDownloadEvent
    data class RecoveryPageCompleted(val page: Int, val totals: RecoveryPageTotals) : ListDownloadEvent
    data class CookieSynced(val result: CookieSyncResult) : ListDownloadEvent
    data class CookiePasted(val result: CookiePasteResult) : ListDownloadEvent
    data class ShowPhotoSelection(
        val id: String,
        val imageUrls: List<String>,
        /** 与 [imageUrls] 等长对应的实况图 mp4 直链（动图项非空、静态图 null），供预览弹窗播放动图。 */
        val imageVideoUrls: List<String?>,
        val initialSelection: Set<Int>?,
        val editable: Boolean,
    ) : ListDownloadEvent
    data object PhotoSelectionCleared : ListDownloadEvent
    data class ShowCollectsFolderPicker(val folders: List<DouyinCollectsFolderRow>) : ListDownloadEvent
    data object CollectsFolderEmpty : ListDownloadEvent
    data class ShowSessionExpiredDialog(val message: String? = null) : ListDownloadEvent
    data object OpenBrowserForLogin : ListDownloadEvent
    data class OpenBrowser(val url: String?) : ListDownloadEvent
    data class OpenedAsPlainUrl(val url: String?) : ListDownloadEvent
    data class EnterAuthorPostsMode(val authorUrl: String, val nickname: String) : ListDownloadEvent
    data class OpenVideoPreview(
        val urls: List<String>,
        val nicknames: List<String>,
        val descriptions: List<String>,
        val position: Int,
    ) : ListDownloadEvent
    data object RequestNotificationPermission : ListDownloadEvent
    data class BatchDownloadEnqueued(val count: Int) : ListDownloadEvent
    data class ListLoadFailed(val message: String?) : ListDownloadEvent
    data object NothingSelected : ListDownloadEvent
    data object NoPlayUrl : ListDownloadEvent
    data object NoPreviewUrl : ListDownloadEvent
    data object SelectAllRejected : ListDownloadEvent
    data object NeedLoginForCollection : ListDownloadEvent
    data object NeedUserOrMix : ListDownloadEvent
    data object UrlInputEmpty : ListDownloadEvent
    data object ShortLinkUnresolved : ListDownloadEvent
    data object AuthorIdMissing : ListDownloadEvent
}
