package com.blitz.downloader.data

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.api.AwemeItem
import com.blitz.downloader.api.DouyinListPage
import com.blitz.downloader.config.AppConfig
import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.RecoveryNames
import com.blitz.downloader.viewmodel.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class IndexedRecoveryFlowTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val app = instrument.targetContext.applicationContext as RecoveryValidationApp
    private val owner = AppConfig.MY_SEC_USER_ID
    private val source = likedListIndexSourceKey(owner)
    private val base = 7310000000000000000L
    private fun item(id: Long, desc: String) = com.google.gson.Gson().fromJson(
        """{"aweme_id":"$id","author":{"nickname":"作者","sec_uid":"author-uid"},"desc":"$desc","create_time":1610000000,"collect_stat":1,"video":{"duration":3000}}""",
        AwemeItem::class.java)

    private fun media(root: File, stem: String) {
        val video = File(root, "${RecoveryNames.root}/videos/$stem.mp4")
        video.parentFile!!.mkdirs()
        instrument.context.assets.open("video-tap.mp4").use { input -> video.outputStream().use(input::copyTo) }
        val cover = File(root, "${RecoveryNames.root}/covers/$stem.png")
        cover.parentFile!!.mkdirs()
        val bitmap = Bitmap.createBitmap(10,10,Bitmap.Config.ARGB_8888)
        cover.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun deepIndexResumesOfflineAndKeepsLegacyCluesAndBrowseAnchor(): Unit = runBlocking {
        val root = File(app.cacheDir, "index-" + UUID.randomUUID())
        val db = AppDatabase.open(app, root.name + ".db")
        try {
            val repo = app.fixtureRepository(db, RecoveryMediaAccess(app, root))
            val index = LikedListIndexRepository(db, repo::scope)
            val browser = LikedListIndexCoordinator(index)
            val worker = LikedIndexRecovery(repo)
            val session = LikedListIndexSessionEntity(source,"like",owner,state="running", maxItems=Int.MAX_VALUE,
                nextCursor=7654321, nextSourcePosition=2000)
            val old = (0 until 2000).map { pos ->
                val desc = if (pos == 1950) "旧命中" else if (pos == 2) "重名" else "缺文件$pos"
                LikedListIndexItemEntity(source, (base+pos).toString(),pos.toLong(),desc,"作者","author-uid",desc,
                    1610000000,false,0,1,0,0)
            }
            db.likedListIndexDao().checkpointPage(session, old)
            index.updateAnchor(owner,old[210].awemeId,210,-33)
            val fresh = item(base+2000,"已匹配")
            val conflict = item(base+2001,"重名")
            val next = browser.checkpoint(index.session(owner)!!, DouyinListPage(listOf(fresh,conflict),true,98765,0),repo.scope())
            for (stem in listOf("作者_旧命中","作者_重名","作者_已匹配")) media(root,stem)
            val before = app.requests.get()
            val result = runCatching {
                worker.run(owner,{}) { p -> if (p.processed == 50) throw CancellationException("模拟退出") }
            }
            assertTrue(result.exceptionOrNull() is CancellationException)
            var progress = IndexMatchProgress()
            var appended = false
            LikedIndexRecovery(repo).run(owner,{}) { p ->
                progress = p
                if (!appended && p.processed >= 50) {
                    appended = true
                    browser.checkpoint(next, DouyinListPage(listOf(item(base+2002,"以后处理")),true,98766,0),repo.scope())
                }
            }
            assertEquals(1952,progress.processed)
            assertEquals(1,progress.added)
            assertEquals(1,progress.review)
            val restored = db.downloadedVideoDao().getByAwemeId(fresh.awemeId)!!
            assertTrue(restored.coverPath.endsWith("作者_已匹配.png"))
            assertEquals("like|collect",restored.userRelation)
            assertNull(db.downloadedVideoDao().getByAwemeId(conflict.awemeId))
            assertNull(db.downloadedVideoDao().getByAwemeId(old[1950].awemeId))
            assertEquals(2,worker.authors(owner,0,12).single().works)
            val saved = index.session(owner)!!
            assertEquals(98766L,saved.nextCursor)
            assertEquals(210L,saved.anchorSourcePosition)
            assertEquals(-33,saved.anchorOffsetPx)
            worker.run(owner,{}) { progress = it }
            assertEquals(1,progress.processed)
            worker.run(owner,{}) { progress = it }
            assertEquals(0,progress.total)
            // 旧作品在正常分页中再次出现，精确资料更新，来源位置保留，作者线索自动消失。
            browser.checkpoint(saved,DouyinListPage(listOf(item(base+1950,"旧命中")),false,0,0),repo.scope())
            worker.run(owner,{}) { progress = it }
            assertEquals(1,progress.added)
            assertEquals(1950L,db.likedListIndexDao().getItem(source,old[1950].awemeId)!!.sourcePosition)
            assertEquals(1,worker.authors(owner,0,12).single().works)
            assertEquals(before,app.requests.get())
        } finally { db.close() }
    }

    @Test fun aliasLetsAlreadyCheckedIndexMatchAfterRename(): Unit = runBlocking {
        val root = File(app.cacheDir, "alias-index-" + UUID.randomUUID())
        val db = AppDatabase.open(app, root.name + ".db")
        try {
            val repo = app.fixtureRepository(db, RecoveryMediaAccess(app, root))
            val index = LikedListIndexRepository(db, repo::scope)
            val session = LikedListIndexSessionEntity(source, "like", owner, state = "running", maxItems = Int.MAX_VALUE)
            db.likedListIndexDao().checkpointPage(session, emptyList())
            val fresh = item(base, "已改名 #话题")
            val saved = LikedListIndexCoordinator(index).checkpoint(session, DouyinListPage(listOf(fresh), true, 9182, 0), repo.scope())
            val otherWorks = (1..1000).map { pos ->
                LikedListIndexItemEntity(source, (base + pos).toString(), pos.toLong(), "其他", "另一作者",
                    "other-id", "无本地文件", 10, false, 0, 1, 0, 0)
            }
            db.likedListIndexDao().checkpointPage(saved.copy(nextSourcePosition = 1001), otherWorks)
            index.updateAnchor(owner, otherWorks.last().awemeId, 1000, -39)
            val browsing = index.session(owner)
            media(root, "旧昵称_已改名")
            val worker = LikedIndexRecovery(repo)
            var progress = IndexMatchProgress()
            worker.run(owner, {}) { progress = it }
            assertEquals(1001, progress.processed)
            assertNull(db.downloadedVideoDao().getByAwemeId(fresh.awemeId))
            val scan = repo.dao.lastCompleteScan()!!.sessionId
            repo.localAuthor.setAlias(scan, "旧昵称", null, RecoveryAuthor("作者", "author-uid"))
            val requests = app.requests.get()
            worker.run(owner, {}) { progress = it }
            assertEquals(1, progress.processed)
            val row = db.downloadedVideoDao().getByAwemeId(fresh.awemeId)!!
            assertEquals("已改名 #话题", row.desc)
            assertTrue(row.coverPath.endsWith("旧昵称_已改名.png"))
            worker.run(owner, {}, fromBeginning = true) { progress = it }
            assertEquals(1001, progress.processed)
            assertEquals(0, progress.added)
            assertEquals(row, db.downloadedVideoDao().getByAwemeId(fresh.awemeId))
            assertEquals(browsing, index.session(owner))
            assertEquals(requests, app.requests.get())
        } finally { db.close() }
    }

    @Test fun stoppedFullRematchKeepsHintsAndResumesOnlyUnfinishedBatches(): Unit = runBlocking {
        val root = File(app.cacheDir, "full-index-" + UUID.randomUUID())
        val db = AppDatabase.open(app, root.name + ".db")
        try {
            val repo = app.fixtureRepository(db, RecoveryMediaAccess(app, root))
            val worker = LikedIndexRecovery(repo)
            val items = db.likedListIndexDao()
            val session = LikedListIndexSessionEntity(source, "like", owner, state = "running",
                maxItems = Int.MAX_VALUE, nextSourcePosition = 102, nextCursor = 8952)
            val old = (0..100).map { pos ->
                val desc = if (pos == 99) "只有旧资料" else "其他$pos"
                LikedListIndexItemEntity(source, (base + pos).toString(), pos.toLong(), desc, "作者",
                    "author-uid", desc, 10, false, 0, 1, 0, 0)
            }
            media(root, "作者_只有旧资料")
            items.checkpointPage(session, old)
            items.updateAnchor(source, old.last().awemeId, 100, -13)
            worker.run(owner, {}) { }
            val marked = items.getItem(source, old[99].awemeId)!!
            val scan = checkNotNull(marked.matchedScan)
            val otherSource = likedListIndexSourceKey("another-owner")
            val otherAccount = marked.copy(awemeId = (base + 101).toString(), sourcePosition = 101,
                recoveryScope = "another-account", recoveryObservedAt = 1L)
            items.checkpointPage(session, listOf(otherAccount))
            items.checkpointPage(session.copy(sourceKey = otherSource, ownerSecUserId = "another-owner"),
                listOf(marked.copy(sourceKey = otherSource)))
            val browsing = items.getSession(source)
            val requests = app.requests.get()
            val result = runCatching {
                worker.run(owner, {}, fromBeginning = true) { p ->
                    if (p.processed == 50) throw CancellationException("模拟在第一批提交后退出")
                }
            }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertEquals(1, worker.authors(owner, 0, 12).single().works)
            val path = "${RecoveryNames.root}/videos/作者_只有旧资料.mp4"
            assertEquals(listOf(marked.awemeId), db.likedRecoveryDao().claimants(scan, path))
            assertEquals(scan, items.getItem(otherSource, marked.awemeId)!!.matchedScan)
            assertEquals(otherAccount, items.getItem(source, otherAccount.awemeId))
            var progress = IndexMatchProgress()
            LikedIndexRecovery(repo).run(owner, {}) { progress = it }
            assertEquals(51, progress.processed)
            assertEquals(1, progress.hints)
            assertNull(db.downloadedVideoDao().getByAwemeId(marked.awemeId))
            worker.run(owner, {}) { progress = it }
            assertEquals(0, progress.total)
            assertEquals(browsing, items.getSession(source))
            assertEquals(requests, app.requests.get())
        } finally { db.close() }
    }

    @Test fun unmatchedRankingCountsBeforePagingAndReordersAfterBinding(): Unit = runBlocking {
        val db = AppDatabase.open(app, "author-sort-" + UUID.randomUUID() + ".db")
        try {
            val dao = db.mediaRecoveryDao()
            val scan = "scan"
            dao.insert(RecoverySession(scan,1,1,state="SCANNED",stage="REVIEW"))
            fun file(path: String, kind: String = "VIDEO") = RecoveryFile(scan,path,path,kind,path,100,1,"hash",
                null,null,false)
            val first = (1..52).map { file("videos/Z_同学_视频$it.mp4") }
            val second = (1..51).map { file("videos/A_视频$it.mp4") }
            val photos = (1..60).map { file("images/A_相册_$it.jpg","IMAGE") }
            dao.insertFiles(first + second + photos + file("videos/孤立.mp4") +
                file("videos/已关联_1.mp4").copy(referenced = true))
            val id = base.toString()
            val detail = item(base,"只有资料").listRecoveryDetail()!!.copy(author="A")
            val gson = com.google.gson.Gson()
            dao.insertWorks(listOf(RecoveryWork(scan,id,detailJson = gson.toJson(detail))))
            dao.insert(RecoveryCandidate(scan,id,"","{}","详情","待人工绑定","REMOTE_ONLY"))
            suspend fun ranked() = rankUnmatched(dao.unboundPaths(scan).first(),dao.remoteOnly(scan).first(),
                listOf("Z","Z_同学"),gson)
            val before = ranked()
            assertEquals(52,before.first().videos)
            assertEquals("Z_同学",before[50].entry.author)
            assertEquals("A",before[52].entry.author)
            assertEquals(51,before[52].videos)
            assertEquals(1,before.count { it.entry.remote != null })
            assertEquals("",before.last().entry.author)
            dao.markReferenced(scan,listOf(first[0].logicalPath,first[1].logicalPath))
            assertEquals("A",ranked().first().entry.author)
        } finally { db.close() }
    }

    @Test fun relinkingMakesAlreadyBrowsedPostsAvailableWithoutRefetch(): Unit = runBlocking {
        val id = System.currentTimeMillis() * 1000L
        val oldName = "曾用昵称$id"
        media(app.fixture, "${oldName}_海边")
        app.mediaRecovery.scan()
        val session = app.mediaRecovery.dao.lastCompleteScan()!!.sessionId
        app.fixturePosts = listOf(item(id, "海边 #晚风"))
        val vm = withContext(Dispatchers.Main) { ListDownloadViewModel(app) }
        try {
            withContext(Dispatchers.Main) { vm.parseAndLoad(ListDownloadViewModel.authorPostsUrl("author-uid"), ListKindChoice.Post) }
            withTimeout(10000) { vm.uiState.first { it.recovery.availablePages == 1 } }
            withContext(Dispatchers.Main) { vm.matchBrowsedPages() }
            withTimeout(20000) { vm.uiState.first { it.recovery.totals?.unmatched == 1 && !it.recovery.backgroundActive } }
            val requests = app.requests.get()
            app.mediaRecovery.localAuthor.setAlias(session, oldName, null, RecoveryAuthor("作者", "author-uid"))
            withTimeout(10000) { vm.uiState.first { it.recovery.availablePages == 1 } }
            withContext(Dispatchers.Main) { vm.matchBrowsedPages() }
            withTimeout(20000) { vm.uiState.first { it.recovery.totals?.added == 1 } }
            val row = app.database.downloadedVideoDao().getByAwemeId(id.toString())!!
            assertEquals("author-uid", row.videoAuthorSecUserId)
            assertEquals("海边 #晚风", row.desc)
            assertTrue(row.filePath.endsWith("${oldName}_海边.mp4"))
            assertEquals(requests, app.requests.get())
        } finally { app.fixturePosts = emptyList() }
    }

    @Test fun explicitPostsPageWritesActualOwnerAndFlags(): Unit = runBlocking {
        val id = System.currentTimeMillis() * 1000L
        val title = "秋天不回来$id"
        val desc = "$title#燕麦系秋天的神#燕麦系"
        media(app.fixture, "作者_$title")
        app.mediaRecovery.scan()
        app.fixturePosts = listOf(item(id,desc).copy(groupId = (id + 1).toString()))
        val vm = withContext(Dispatchers.Main) { ListDownloadViewModel(app) }
        try {
            withContext(Dispatchers.Main) { vm.parseAndLoad(ListDownloadViewModel.authorPostsUrl("author-uid"),ListKindChoice.Post) }
            withTimeout(10000) { vm.uiState.first { it.recovery.availablePages == 1 } }
            withContext(Dispatchers.Main) { vm.matchBrowsedPages() }
            withTimeout(20000) { vm.uiState.first { it.recovery.totals?.added == 1 } }
            val row = app.database.downloadedVideoDao().getByAwemeId(id.toString())!!
            assertEquals(DownloadSourceType.POST,row.downloadType)
            assertEquals("author-uid",row.sourceOwnerSecUserId)
            assertEquals("collect",row.userRelation)
            assertEquals(desc, row.desc)
            assertEquals("${RecoveryNames.root}/videos/作者_$title.mp4", row.filePath)
            assertEquals("${RecoveryNames.root}/covers/作者_$title.png", row.coverPath)
            assertNull(app.database.downloadedVideoDao().getByAwemeId((id + 1).toString()))
        } finally { app.fixturePosts = emptyList() }
    }
}
