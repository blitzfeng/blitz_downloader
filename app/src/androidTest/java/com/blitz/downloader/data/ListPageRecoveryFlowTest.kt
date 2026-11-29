package com.blitz.downloader.data

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.api.*
import com.blitz.downloader.model.RecoveryNames
import com.blitz.downloader.model.ManageGridItem
import com.blitz.downloader.model.hasUnknownHistory
import com.blitz.downloader.config.AppConfig
import com.blitz.downloader.adapter.ManageGridAdapter
import com.blitz.downloader.viewmodel.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** 走列表下载 ViewModel 的实际入口，HTTP 通过合成响应结束，文件和备份均在独立验证包目录。 */
class ListPageRecoveryFlowTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val app = instrument.targetContext.applicationContext as RecoveryValidationApp

    @Test fun manualPagesRestoreVideoAndCoverAndRespectFailures(): Unit = runBlocking {
        val id = (System.currentTimeMillis() * 1000).toString()
        val unknown = (id.toLong() + 1).toString()
        val thirdId = (id.toLong() + 2).toString()
        val cancelledId = (id.toLong() + 3).toString()
        val root = File(app.fixture, RecoveryNames.root)
        val media = File(root, "videos/作者_${id}.mp4")
        media.parentFile!!.mkdirs()
        val original = instrument.context.assets.open("video-tap.mp4").use { it.readBytes() }
        media.writeBytes(original)
        val cancelledMedia = File(media.parentFile, "作者_${cancelledId}.mp4")
        cancelledMedia.writeBytes(original)
        val cover = File(root, "covers/作者_${id}.png")
        cover.parentFile!!.mkdirs()
        val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        cover.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
        bitmap.recycle()
        val requests = AtomicInteger()
        val detailBefore = app.requests.get()
        app.detailStatus = 403
        val status = AtomicInteger(200)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val n = requests.incrementAndGet()
            val work = when (n) {
                2 -> unknown
                3 -> thirdId
                8 -> cancelledId
                else -> id
            }
            val raw = """{"status_code":0,"has_more":${if (n<=2) 1 else 0},"max_cursor":20,"aweme_list":[{"aweme_id":"$work","author":{"nickname":"作者","sec_uid":"fixture"},"create_time":1600000000,"desc":"测试","collect_stat":1,"statistics":{"digg_count":1234,"collect_count":56},"video":{"duration":3000}}]}"""
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(status.get())
                .message("fixture").body(raw.toResponseBody("application/json".toMediaType())).build()
        }.build()
        app.listTransport = Retrofit.Builder().baseUrl("https://example.invalid/").client(client)
            .addConverterFactory(GsonConverterFactory.create()).build().create(DouyinApiService::class.java)
        val originalSession = app.recoveryTestSession
        val oldCookie = DouyinApiClient.globalCookie
        DouyinApiClient.globalCookie = "sessionid=fixture"
        val vm = withContext(Dispatchers.Main) { ListDownloadViewModel(app) }
        suspend fun awaitPanel(test: (ListRecoveryPanel) -> Boolean): ListRecoveryPanel =
            withTimeoutOrNull(15000) { vm.uiState.first { test(it.recovery) }.recovery }
                ?: throw AssertionError("等待分页状态超时，请求数 ${requests.get()}，界面 ${vm.uiState.value}")
        try {
            app.mediaRecovery.scan()
            val generation = app.mediaRecovery.dao.lastCompleteScan()!!.sessionId
            val profile = "https://www.douyin.com/user/fixture"
            suspend fun browse(action: () -> Unit) {
                val before = requests.get()
                withContext(Dispatchers.Main) { action() }
                withTimeout(15000) {
                    vm.uiState.first { requests.get() > before && it.recovery.cachedPages > 0 && it.status is ListStatus.Loaded }
                }
            }
            suspend fun enable() = withContext(Dispatchers.Main) { vm.setRecoveryEnabled(true) }
            suspend fun disable() = withContext(Dispatchers.Main) { vm.setRecoveryEnabled(false) }

            val manager = withContext(Dispatchers.Main) {
                ManageVideoViewModel(app).apply { loadInitialIfNeeded(); applyAuthorFilter("fixture", "作者") }
            }
            enable()
            awaitPanel { it.ready && it.cachedPages == 0 }
            withContext(Dispatchers.Main) {
                vm.parseAndLoad(profile, ListKindChoice.Like)
                vm.loadNextListPage()
            }
            assertEquals(0, requests.get())
            disable()
            browse { vm.parseAndLoad(profile, ListKindChoice.Like) }
            browse { vm.loadNextListPage() }
            awaitPanel { it.cachedPages == 2 && it.availablePages == 2 }
            assertNull(app.database.downloadedVideoDao().getByAwemeId(id))
            app.recoveryTestSession = "sessionid=different-fixture"
            withContext(Dispatchers.Main) { vm.matchBrowsedPages() }
            awaitPanel { it.canRetry && it.error?.contains("登录状态已变化") == true }
            assertEquals(2, requests.get())
            app.recoveryTestSession = originalSession
            val completed = async(start = CoroutineStart.UNDISPATCHED) {
                vm.events.filterIsInstance<ListDownloadEvent.RecoveryPageCompleted>().take(3).toList()
            }
            app.databaseBackupCoordinator.maintenance.exclusive {
                withContext(Dispatchers.Main) { vm.retryRecoveryPage() }
                awaitPanel { it.page == 1 && it.writing && it.backgroundActive }
                browse { vm.loadNextListPage() }
                assertEquals(2, vm.uiState.value.recovery.cachedPages)
                assertEquals(3, vm.uiState.value.totalCount)
                assertTrue(vm.uiState.value.visibleItems.any { it.id == thirdId })
                assertNull(app.database.downloadedVideoDao().getByAwemeId(id))
                withContext(Dispatchers.Main) { vm.toggleSelectAll() }
            }
            awaitPanel { it.page == 2 && !it.backgroundActive && it.availablePages == 1 && it.totals?.unmatched == 1 }
            assertFalse(completed.isCompleted)
            withContext(Dispatchers.Main) { vm.matchBrowsedPages() }
            awaitPanel { it.page == 3 && !it.backgroundActive && it.totals?.unmatched == 1 }
            val pages = withTimeout(15000) { completed.await() }
            assertEquals(listOf(1, 2, 3), pages.map { it.page })
            assertEquals(listOf(1, 0, 0), pages.map { it.totals.added })
            assertEquals(2, vm.uiState.value.selectedCount)
            assertEquals(3, requests.get())
            val row = app.database.downloadedVideoDao().getByAwemeId(id)!!
            assertEquals(RecoveryNames.root + "/videos/" + media.name, row.filePath)
            assertEquals(RecoveryNames.root + "/covers/" + cover.name, row.coverPath)
            assertArrayEquals(original,media.readBytes())
            assertTrue(row.hasUnknownHistory)
            assertEquals("like", row.downloadType)
            assertEquals("like|collect", row.userRelation)
            assertEquals(AppConfig.MY_SEC_USER_ID, row.sourceOwnerSecUserId)
            assertEquals("作者", row.userName)
            assertEquals("fixture", row.videoAuthorSecUserId)
            assertEquals("测试", row.desc)
            assertEquals(1600000000L, row.createTime)
            assertEquals(1234L, row.diggCount)
            assertEquals(56L, row.collectCount)
            assertEquals(media.lastModified(), row.createdAtMillis)
            assertTrue(row.mediaWidth > 0 && row.mediaHeight > 0)
            app.database.downloadedVideoDao().update(row.copy(watched = true, exportCount = 2, tagEditCount = 3,
                desc = "", videoAuthorSecUserId = "", collectCount = 0))
            disable()
            browse { vm.parseAndLoad(profile, ListKindChoice.Collection) }
            enable()
            awaitPanel { it.page == 1 && it.totals?.existing == 1 }
            disable()
            withContext(Dispatchers.Main) {
                vm.recoverySourceChanged()
                vm.parseAndLoad(null, ListKindChoice.CollectsFolder)
            }
            withTimeout(15000) { vm.uiState.first { it.status == ListStatus.CollectsEmpty } }
            status.set(403)
            withContext(Dispatchers.Main) { vm.onCollectsFolderPicked(DouyinCollectsFolderRow("123","收藏夹")) }
            withTimeout(15000) { vm.uiState.first { it.status is ListStatus.Error } }
            assertEquals(0, vm.uiState.value.recovery.cachedPages)
            status.set(200)
            browse { vm.onCollectsFolderPicked(DouyinCollectsFolderRow("123","收藏夹")) }
            enable()
            awaitPanel { it.totals?.existing == 1 }
            assertEquals(1, vm.uiState.value.recovery.totals?.updated)
            withTimeout(15000) {
                manager.uiState.first { state -> state.items.any { it.entity.awemeId == id && it.entity.userRelation == "like|收藏夹" } }
            }
            val enriched = app.database.downloadedVideoDao().getByAwemeId(id)!!
            assertEquals(row.copy(downloadType = "collects", userRelation = "like|收藏夹", collectId = "123",
                collectionType = "收藏夹", watched = true, exportCount = 2, tagEditCount = 3), enriched)
            assertTrue(app.database.videoTagDao().getTagsForVideo(id).isEmpty())
            withContext(Dispatchers.Main) {
                val adapter = ManageGridAdapter()
                val themed = android.view.ContextThemeWrapper(app, com.blitz.downloader.R.style.Theme_BlitzDownloader)
                val holder = adapter.onCreateViewHolder(android.widget.FrameLayout(themed), 0)
                fun chips(item: com.blitz.downloader.data.db.DownloadedVideoEntity): List<String> {
                    holder.bind(ManageGridItem(item), false, false)
                    val tags = holder.itemView.findViewById<android.widget.LinearLayout>(com.blitz.downloader.R.id.tagContainer)
                    return (0 until tags.childCount).map { (tags.getChildAt(it) as android.widget.TextView).text.toString() }
                }
                assertEquals(listOf("♥ 喜欢", "收藏夹"), chips(enriched))
                assertEquals(chips(enriched.copy(restoredFromFiles = false)), chips(enriched))
            }
            assertEquals(7, requests.get())
            disable()
            browse { vm.parseAndLoad(profile, ListKindChoice.Collection) }
            app.databaseBackupCoordinator.maintenance.exclusive {
                withContext(Dispatchers.Main) { vm.matchBrowsedPages() }
                awaitPanel { it.backgroundActive && it.writing }
                withContext(Dispatchers.Main) { vm.stopBackgroundMatch() }
                awaitPanel { !it.backgroundActive && it.availablePages == 1 }
            }
            browse { vm.parseAndLoad(profile, ListKindChoice.Like) }
            assertNull(app.database.downloadedVideoDao().getByAwemeId(cancelledId))
            assertEquals(9, requests.get())
            assertEquals(detailBefore, app.requests.get())
            assertEquals(generation, app.mediaRecovery.dao.lastCompleteScan()!!.sessionId)
            assertNotNull(app.mediaRecovery.dao.provenance(id))
        } finally {
            withContext(Dispatchers.Main) { vm.setRecoveryEnabled(false) }
            app.recoveryTestSession = originalSession
            app.detailStatus = 200
            media.delete()
            cover.delete()
            cancelledMedia.delete()
            app.listTransport = null
            DouyinApiClient.globalCookie = oldCookie
        }
    }
}
