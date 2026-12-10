package com.blitz.downloader.data

import android.os.Debug
import androidx.room.withTransaction
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.api.RecoveryDetailFetcher
import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.RecoveryInputs
import com.blitz.downloader.model.sha256
import com.blitz.downloader.model.RecoveryNames
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** 合成目录和库均使用独立验证包的私有空间，网络在 OkHttp 拦截器内返回。 */
class RecoveryWorkflowTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as com.blitz.downloader.BlitzApp
    private val token = UUID.randomUUID().toString()
    private val storage = File(app.cacheDir,"media-fixture-$token")
    private val root = File(storage,RecoveryNames.root)
    private val work = "7390000000000000001"
    private val another = "7390000000000000002"
    private val db = AppDatabase.open(app,"workflow-$token.db")
    private val access = RecoveryMediaAccess(app,storage)
    private val video by lazy { InstrumentationRegistry.getInstrumentation().context.assets.open("video-tap.mp4").use { it.readBytes() } }
    private val calls = AtomicInteger()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        calls.incrementAndGet()
        val id = chain.request().url.queryParameter("aweme_id")!!
        val json = """{"status_code":0,"aweme_detail":{"aweme_id":"$id","create_time":1234567890,"desc":"合成描述","author":{"nickname":"合成作者","sec_uid":"fixture"},"video":{"duration":1000}}}"""
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(json.toResponseBody("application/json".toMediaType())).build()
    }.build()
    private val repo = MediaRecoveryRepository(db,access,RecoveryDetailFetcher(client),
        RecoveryBackupStore(app,db,access), app.databaseBackupCoordinator.maintenance, cookie = { "sessionid=fixture" })
    private val dao = db.mediaRecoveryDao()
    private fun file(name: String,value: String): File = File(root,name).also { f ->
        f.parentFile!!.mkdirs()
        f.writeText(value)
    }
    @org.junit.After fun close() { db.close() }

    @Test fun deleteOnlyConfirmedDuplicateAndReconcileMissingScanRow(): Unit = runBlocking {
        val original = file("videos/作者_同名.mp4", "视频")
        val copy = file("videos/作者_同名（1）.mp4", "视频")
        val cover = file("covers/作者_同名.jpg", "封面")
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val cached = ListPageRecovery.open(repo, session)
        val path = copy.relativeTo(storage).invariantSeparatorsPath
        val plan = repo.previewFileDeletion(session, path)
        val modified = copy.lastModified()
        copy.writeText("变化")
        assertTrue(copy.setLastModified(modified))
        assertTrue(runCatching { repo.deleteUnmatched(plan) }.isFailure)
        assertNotNull(dao.file(session, path))
        copy.writeText("视频")
        assertTrue(copy.setLastModified(modified))
        repo.deleteUnmatched(plan)
        assertFalse(copy.exists())
        assertTrue(original.isFile && cover.isFile)
        assertNull(dao.file(session, path))
        assertTrue(runCatching { cached.checkIndexCurrent() }.isFailure)
        val remaining = original.relativeTo(storage).invariantSeparatorsPath
        assertTrue(original.delete())
        val cleanup = repo.previewFileDeletion(session, remaining)
        assertNull(cleanup.digest)
        repo.deleteUnmatched(cleanup)
        assertEquals(0, dao.unmatchedCounts(session).first().localFiles)
    }

    @Test fun deleteRechecksDownloadAndConfirmedAlbumMember(): Unit = runBlocking {
        val image = file("images/作者_图集_02.jpg", "图片")
        val path = image.relativeTo(storage).invariantSeparatorsPath
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val plan = repo.previewFileDeletion(session, path)
        dao.insertWorks(listOf(RecoveryWork(session, work)))
        val first = path.replace("_02.jpg", "_01.jpg")
        val inputs = RecoveryInputs(first, listOf(first, path))
        val confirmed = RecoveryCandidate(session, work, first, repo.gson.toJson(inputs), "", "", "CONFIRMED")
        dao.insert(confirmed)
        assertTrue(runCatching { repo.deleteUnmatched(plan) }.isFailure)
        assertTrue(image.isFile)
        dao.deleteCandidate(confirmed)
        db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = work, downloadType = "post",
            userName = "作者", mediaType = "image", filePath = first))
        assertTrue(runCatching { repo.deleteUnmatched(plan) }.isFailure)
        assertNotNull(dao.file(session, path))
        assertTrue(image.isFile)
    }

    @Test fun remoteDeletionRejectsWorkDownloadedSinceDialogOpened(): Unit = runBlocking {
        file("videos/相同标题.mp4", "另一个文件")
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        dao.insertWorks(listOf(RecoveryWork(session, work)))
        val candidate = RecoveryCandidate(session, work, "", "{}", "", "", "REMOTE_ONLY")
        dao.insert(candidate)
        val plan = UnmatchedDeletion.Remote(candidate)
        db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = work, downloadType = "post", userName = "作者"))
        assertTrue(runCatching { repo.deleteUnmatched(plan) }.isFailure)
        assertNotNull(db.downloadedVideoDao().getByAwemeId(work))
        assertEquals(candidate, dao.candidates(session, work).single())
        assertEquals(1, dao.unboundPaths(session).first().size)
    }

    @Test fun localAlbumRejectsConflictingMembersAndChangedFiles(): Unit = runBlocking {
        val one = file("images/同名_作品_01.png", "图片一")
        val two = file("images/同名_作品_02.png", "图片二")
        file("images/同名_其他作品_01.png", "其他图片")
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val first = one.relativeTo(storage).invariantSeparatorsPath
        val second = two.relativeTo(storage).invariantSeparatorsPath
        val plan = repo.planLocalAlbum(session, second)
        assertEquals(listOf(first, second), plan.inputs.members)
        val other = RecoveryCandidate(session, work, "另一主图", repo.gson.toJson(RecoveryInputs("另一主图",
            listOf("另一主图", second))), "", "", "CONFIRMED")
        dao.insertWorks(listOf(RecoveryWork(session, work)))
        dao.insert(other)
        assertTrue(runCatching { repo.prepareLocalAlbum(plan) }.isFailure)
        dao.deleteCandidate(other)
        two.appendText("已更改")
        assertTrue(runCatching { repo.prepareLocalAlbum(plan) }.isFailure)
        assertNull(dao.work(session, localFileId(first)))
        assertNull(db.downloadedVideoDao().getByAwemeId(localFileId(first)))
        assertEquals(0, calls.get())
    }

    private suspend fun prepare(vararg ids: String): RecoveryPreview {
        ids.forEach { file("videos/作者_描述_${it}.mp4","").writeBytes(video) }
        repo.initialize()
        assertEquals(0,calls.get())
        repo.scan()
        val id = dao.latest().first()!!.sessionId
        assertEquals(0,db.downloadedVideoDao().getAll().size)
        assertEquals(0,calls.get())
        repo.query(id)
        assertEquals(ids.size,calls.get())
        ids.forEach {
            val c = dao.candidates(id,it).single()
            assertTrue(c.state in setOf("READY","REVIEW"))
            repo.review(c,true)
            assertTrue(runCatching { repo.review(c,false) }.isFailure)
        }
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
        return repo.writer.preview(ids.map { dao.candidates(id,it).single() })
    }

    @Test fun offlineAuthorRecoveryWritesLocalMetadataAndExactNumberedCoversOnce(): Unit = runBlocking {
        val offline = MediaRecoveryRepository(db, access, RecoveryDetailFetcher(client), repo.backups,
            app.databaseBackupCoordinator.maintenance, cookie = { null })
        val author = "离线_作者"
        val original = file("videos/${author}_日落.mp4", "").also { it.writeBytes(video) }
        file("videos/${author}_日落（1）.mp4", "").writeBytes(video)
        file("videos/${author}_无封面.mp4", "").writeBytes(video)
        file("videos/其他_日落.mp4", "").writeBytes(video)
        val cover = flatCover("${author}_日落")
        val numberedCover = flatCover("${author}_日落（1）")
        offline.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val observed = listItem(work, 3000).let { it.copy(author = com.blitz.downloader.api.Author(nickname = author, secUid = "fixture-author", avatarThumb = null)) }
        val page = LoadedRecoveryPage.capture(listOf(observed), "Posts", repo.scope(), RecoveryListSource(DownloadSourceType.POST))
        ListPageRecovery.open(repo, session).process(page, {}) { _, _ -> }
        val plan = offline.localAuthor.plan(session, author)
        assertEquals(3, plan.videos.size)
        assertEquals("fixture-author", plan.authorId)
        assertTrue(dao.works(session).isEmpty())
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
        val preview = offline.localAuthor.prepareConfirmed(plan)
        offline.writer.commit(preview)
        offline.writer.commit(preview)
        val rows = db.downloadedVideoDao().getAll().filter { it.restoredFromFiles }.associateBy { it.desc }
        assertEquals(setOf("日落", "日落（1）", "无封面"), rows.keys)
        val first = rows.getValue("日落")
        assertEquals(cover, first.coverPath)
        assertEquals(numberedCover, rows.getValue("日落（1）").coverPath)
        assertTrue(rows.getValue("无封面").coverPath.isEmpty())
        assertEquals(original.lastModified(), first.createdAtMillis)
        assertTrue(first.mediaWidth > 0 && first.mediaHeight > 0)
        assertEquals(0L, first.createTime)
        assertEquals("", first.userRelation)
        assertEquals("fixture-author", first.videoAuthorSecUserId)
        assertNull(RecoveryNames.workId(first.awemeId))
        val metadata = offline.gson.fromJson(dao.work(session,first.awemeId)!!.detailJson,
            com.blitz.downloader.model.RecoveryDetail::class.java)
        assertTrue(metadata.durationMs > 0)
        assertTrue(dao.provenance(first.awemeId) != null)
        assertTrue(dao.batch(preview.parts.single())!!.verifiedAt > 0)
        assertTrue(offline.localAuthor.plan(session, author).videos.isEmpty())
        val revisit = LoadedRecoveryPage.capture(listOf(observed.copy(desc = "日落 #傍晚")), "Posts", repo.scope())
        val result = ListPageRecovery.open(repo, session).process(revisit, {}) { _, _ -> }
        assertEquals(1, result.skipped)
        assertTrue(dao.candidates(session, work).isEmpty())
        offline.scan()
        assertTrue(offline.localAuthor.plan(dao.lastCompleteScan()!!.sessionId,author).videos.isEmpty())
        assertEquals(0, calls.get())
    }

    @Test fun localAuthorPreviewSpansPagesAndAvoidsDisputedFiles(): Unit = runBlocking {
        val author = "跨页作者"
        for (i in 1..52) file("videos/${author}_视频$i.mp4", "").writeBytes(video)
        val cover = flatCover("${author}_视频1")
        File(storage, cover).copyTo(file("covers/${author}_视频1.jpg", ""), overwrite = true)
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val competing = "${RecoveryNames.root}/videos/${author}_视频2.mp4"
        dao.insertWorks(listOf(RecoveryWork(session, work)))
        dao.insert(RecoveryCandidate(session, work, competing, "{}", "列表", "需核对", "REVIEW"))
        val plan = repo.localAuthor.plan(session, author)
        assertEquals(51, plan.videos.size)
        assertEquals(1, plan.skipped)
        assertFalse(plan.videos.any { it.path == competing })
        assertNull(plan.videos.single { it.title == "视频1" }.cover)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
    }

    @Test fun authorConfirmationRechecksBindingsAndAmbiguousAuthorIds(): Unit = runBlocking {
        val name = "重名作者"
        val main = "videos/${name}_本地.mp4"
        file(main, "").writeBytes(video)
        file("videos/${name}_未完成.mp4", "无效视频")
        listOf("old-a", "old-b").forEach { id ->
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, userName = name,
                videoAuthorSecUserId = id, downloadType = DownloadSourceType.POST))
        }
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val plan = repo.localAuthor.plan(session, name)
        assertTrue(plan.authorId.isEmpty())
        assertEquals(1, plan.videos.size)
        assertEquals(1, plan.skipped)
        repo.attach(session, "${RecoveryNames.root}/$main", work)
        assertTrue(runCatching { repo.localAuthor.prepareConfirmed(plan) }.isFailure)
        assertEquals(2, db.downloadedVideoDao().getAll().size)
        assertTrue(dao.history().first().isEmpty())
    }

    @Test fun nicknameOnlyTargetCanRestoreLocalFilesWithoutGuessingAnAccount(): Unit = runBlocking {
        val target = RecoveryAuthor("库内昵称", "")
        val oldName = "文件昵称"
        db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = another, downloadType = DownloadSourceType.POST,
            userName = target.nickname))
        file("videos/${oldName}_晚风.mp4", "").writeBytes(video)
        flatCover("${oldName}_晚风")
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        repo.localAuthor.setAlias(session, oldName, null, target)
        val plan = repo.localAuthor.plan(session, oldName)
        val observed = listItem(work, 3000).copy(author = com.blitz.downloader.api.Author(nickname = target.nickname,
            secUid = "unknown-identity", avatarThumb = null))
        val page = LoadedRecoveryPage.capture(listOf(observed), "Posts", repo.scope())
        assertEquals(0, ListPageRecovery.open(repo, session).process(page, {}) { _, _ -> }.added)
        repo.writer.commit(repo.localAuthor.prepareConfirmed(plan))
        val row = db.downloadedVideoDao().getByAwemeId(localFileId(plan.videos.single().path))!!
        assertEquals(target.nickname, row.userName)
        assertTrue(row.videoAuthorSecUserId.isBlank())
    }

    @Test fun renamedAuthorRecoversPostsAndMissingWorksWithSeparateIdentities(): Unit = runBlocking {
        val oldName = "过去的昵称"
        val target = RecoveryAuthor("当前昵称", "right")
        val namesake = RecoveryAuthor(target.nickname, "other")
        dao.rememberAuthors(listOf(target, namesake))
        for (title in listOf("晚风", "消失的作品（1）")) {
            file("videos/${oldName}_$title.mp4", "").writeBytes(video)
            flatCover("${oldName}_$title")
        }
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val originalPlan = repo.localAuthor.plan(session, oldName)
        fun observed(id: String, author: RecoveryAuthor) = listItem(id, 3000).copy(
            author = com.blitz.downloader.api.Author(nickname = author.nickname, secUid = author.secUserId, avatarThumb = null))
        val items = listOf(observed(another, namesake), observed(work, target))
        val page = LoadedRecoveryPage.capture(items, "Posts", repo.scope())
        val original = ListPageRecovery.open(repo, session)
        assertEquals(0, original.process(page, {}) { _, _ -> }.added)
        repo.localAuthor.setAlias(session, oldName, null, target)
        assertTrue(runCatching { original.process(page, {}) { _, _ -> } }.isFailure)
        assertTrue(runCatching { repo.localAuthor.prepareConfirmed(originalPlan) }.isFailure)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
        val mapped = dao.authorAliases().first().single()
        assertEquals(mapped, AppDatabase.open(app, "workflow-$token.db").let {
            try { it.mediaRecoveryDao().authorAliases().first().single() } finally { it.close() }
        })
        val detail = items.last().listRecoveryDetail()!!
        val json = repo.gson.toJson(detail)
        dao.insertWorks(listOf(RecoveryWork(session, work, "SUCCESS", detailJson = json, detailHash = sha256(json),
            fetchedAt = System.currentTimeMillis(), authScopeHash = repo.scope())))
        repo.match(session)
        val suggestion = dao.candidates(session, work).single()
        assertEquals("READY", suggestion.state)
        assertTrue(suggestion.groupKey.endsWith("${oldName}_晚风.mp4"))
        assertEquals(1, ListPageRecovery.open(repo, session).process(page, {}) { _, _ -> }.added)
        val row = db.downloadedVideoDao().getByAwemeId(work)!!
        assertNull(db.downloadedVideoDao().getByAwemeId(another))
        assertEquals(target.nickname, row.userName)
        assertEquals(target.secUserId, row.videoAuthorSecUserId)
        assertTrue(row.coverPath.endsWith("${oldName}_晚风.png"))
        val plan = repo.localAuthor.plan(session, oldName)
        assertEquals(listOf("消失的作品（1）"), plan.videos.map { it.title })
        repo.localAuthor.setAlias(session, oldName, mapped, namesake)
        assertTrue(runCatching { repo.localAuthor.prepareConfirmed(plan) }.isFailure)
        repo.localAuthor.setAlias(session, oldName, dao.authorAliases().first().single(), null)
        assertEquals(oldName, repo.localAuthor.plan(session, oldName).displayAuthor)
        repo.localAuthor.setAlias(session, oldName, null, target)
        val finalPlan = repo.localAuthor.plan(session, oldName)
        repo.writer.commit(repo.localAuthor.prepareConfirmed(finalPlan))
        val local = db.downloadedVideoDao().getByAwemeId(localFileId(finalPlan.videos.single().path))!!
        assertEquals(target.nickname, local.userName)
        assertEquals(target.secUserId, local.videoAuthorSecUserId)
        assertTrue(local.coverPath.endsWith("${oldName}_消失的作品（1）.png"))
        assertEquals(0, calls.get())
    }

    private fun listItem(id: String, duration: Int) = com.google.gson.Gson().fromJson(
        """{"aweme_id":"$id","author":{"nickname":"作者","sec_uid":"fixture"},"create_time":1600000000,"desc":"晚风 #日落","video":{"duration":$duration}}""",
        com.blitz.downloader.api.AwemeItem::class.java)

    @Test fun missingScannedVideoDoesNotBlockOtherPostsInThePage(): Unit = runBlocking {
        val missing = file("videos/作者_${work}.mp4", "").also { it.writeBytes(video) }
        file("videos/作者_${another}.mp4", "").writeBytes(video)
        val cover = flatCover("作者_${another}")
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val engine = ListPageRecovery.open(repo, session)
        assertTrue(missing.delete())
        val page = LoadedRecoveryPage.capture(listOf(listItem(work,3000),listItem(another,3000)), "Posts", repo.scope())
        val result = engine.process(page, {}) { _, _ -> }
        assertEquals(1, result.added)
        assertEquals(1, result.review)
        assertNull(db.downloadedVideoDao().getByAwemeId(work))
        assertEquals(cover, db.downloadedVideoDao().getByAwemeId(another)!!.coverPath)
        assertTrue(dao.candidates(session, work).single().reason.contains(missing.name))
        assertEquals(1, engine.process(page, {}) { _, _ -> }.existing)
    }

    @Test fun coverMovedAfterStagingDoesNotBlockAnotherPostsVideo(): Unit = runBlocking {
        for (id in listOf(work, another)) {
            file("videos/作者_${id}.mp4", "").writeBytes(video)
            flatCover("作者_${id}")
        }
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val page = LoadedRecoveryPage.capture(listOf(listItem(work,3000),listItem(another,3000)), "Posts", repo.scope())
        val result = ListPageRecovery.open(repo, session).process(page, {}) { _, writing ->
            if (writing) assertTrue(File(root, "covers/作者_${work}.png").delete())
        }
        assertEquals(1, result.added)
        assertEquals(1, result.review)
        assertNull(db.downloadedVideoDao().getByAwemeId(work))
        assertNotNull(db.downloadedVideoDao().getByAwemeId(another))
        assertEquals("STALE", dao.candidates(session, work).single().state)
    }

    @Test fun movedVideoDuringCommitChecksLeavesOnlyThatItemStale(): Unit = runBlocking {
        val files = listOf(work, another).map { id ->
            file("videos/作者_${id}.mp4", "").also { it.writeBytes(video) }
        }
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val engine = ListPageRecovery.open(repo, session)
        val page = LoadedRecoveryPage.capture(listOf(listItem(work,3000),listItem(another,3000)), "Posts", repo.scope())
        val task = app.databaseBackupCoordinator.maintenance.exclusive {
            val writing = async(Dispatchers.IO) { engine.process(page, {}) { _, _ -> } }
            withTimeout(10000) { dao.history().first { batches -> batches.any { it.state == "PLANNED" } } }
            assertTrue(files.first().delete())
            writing
        }
        val result = withTimeout(20000) { task.await() }
        assertEquals(1, result.added)
        assertEquals(1, result.review)
        assertNull(db.downloadedVideoDao().getByAwemeId(work))
        assertNotNull(db.downloadedVideoDao().getByAwemeId(another))
        assertEquals(1, dao.history().first().count { it.state == "COMMITTED" && it.verifiedAt > 0 })
    }

    private fun flatCover(stem: String): String {
        val cover = file("covers/$stem.png", "")
        val image = android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            cover.outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        } finally { image.recycle() }
        return "${RecoveryNames.root}/covers/${cover.name}"
    }

    private suspend fun ambiguousListFixture(): ListPageRecovery {
        for (stem in listOf("作者_晚风", "作者_晚风（1）")) {
            file("videos/$stem.mp4", "").writeBytes(video)
            flatCover(stem)
        }
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val engine = ListPageRecovery.open(repo, session)
        assertEquals(1, engine.processItem(listItem(work, 3000)).review)
        // 模拟升级前保存在同一作品两个路径上的提示。
        db.openHelper.writableDatabase.execSQL("UPDATE media_recovery_candidate SET reason='旧文件名吻合，画面证据不足，请复核' WHERE sessionId=?", arrayOf(session))
        return engine
    }

    private suspend fun ListPageRecovery.processItem(item: com.blitz.downloader.api.AwemeItem) =
        process(LoadedRecoveryPage.capture(listOf(item), "喜欢", repo.scope()), {}) { _, _ -> }

    @Test fun revisitPreservesManualPickAndExistingRowsHideOldReviewReasons(): Unit = runBlocking {
        val engine = ambiguousListFixture()
        val session = engine.session
        val candidates = dao.candidates(session,work)
        assertEquals(2, candidates.size)
        val chosen = candidates.single { it.groupKey.endsWith("（1）.mp4") }
        repo.review(chosen, true)
        val pending = listOf("REVIEW","STALE")
        assertTrue(dao.page(session,pending,0).first().isEmpty())
        val confirmed = dao.page(session,listOf("CONFIRMED"),0).first().single()
        val preview = repo.writer.preview(listOf(confirmed))
        val savedWork = dao.work(session,work)!!
        dao.update(savedWork.copy(fetchedAt = savedWork.fetchedAt - 86_400_001))
        val item = listItem(work,3000).copy(statistics = com.blitz.downloader.api.Statistics(diggCount=37,collectCount=11))
        val folder = LoadedRecoveryPage.capture(listOf(item), "收藏夹", repo.scope(), RecoveryListSource("collects", "8", "舞蹈"))
        assertEquals(RecoveryPageTotals(confirmed=1),engine.process(folder,{}) { _,_ -> })
        assertEquals(confirmed,dao.page(session,listOf("CONFIRMED"),0).first().single())
        assertEquals(1,dao.pendingConfirmed(session).first().size)
        assertNull(db.downloadedVideoDao().getByAwemeId(work))
        repo.writer.commit(preview)
        val row = db.downloadedVideoDao().getByAwemeId(work)!!
        assertEquals("舞蹈",row.userRelation)
        assertEquals("8",row.collectId)
        assertEquals(chosen.groupKey,row.filePath)
        assertTrue(row.coverPath.endsWith("（1）.png"))
        assertEquals(RecoveryPageTotals(existing=1, updated=1),engine.processItem(item))
        assertEquals(37L, db.downloadedVideoDao().getByAwemeId(work)!!.diggCount)
        assertEquals(RecoveryPageTotals(existing=1),engine.processItem(item))
        assertTrue(dao.page(session,pending,0).first().isEmpty())
        assertEquals(0,dao.pendingConfirmed(session).first().size)
        assertEquals(0,calls.get())
    }

    @Test fun changedWorkKeepsManualChoiceForExplicitReviewEvenWithoutMatchingName(): Unit = runBlocking {
        val engine = ambiguousListFixture()
        val session = engine.session
        val chosen = dao.candidates(session,work).first()
        repo.review(chosen,true)
        val revised = listItem(work,3000).copy(desc="修改后的作品描述")
        repeat(2) { assertEquals(RecoveryPageTotals(review=1),engine.processItem(revised)) }
        val stale = dao.candidates(session,work).single { it.state == "STALE" }
        assertEquals(chosen.groupKey,stale.groupKey)
        assertTrue(stale.reason.contains("作品资料已变化"))
        assertTrue(dao.page(session,listOf("STALE"),0).first().contains(stale))
        assertNull(db.downloadedVideoDao().getByAwemeId(work))
    }

    @Test fun excludingOneCandidateStillReevaluatesOthersAndDownloadHidesOldSuggestions(): Unit = runBlocking {
        val engine = ambiguousListFixture()
        val session = engine.session
        val excluded = dao.candidates(session,work).single { it.groupKey.endsWith("（1）.mp4") }
        repo.review(excluded,false)
        assertEquals(1,dao.page(session,listOf("REVIEW","STALE"),0).first().size)
        assertEquals(1,engine.processItem(listItem(work,3000)).added)
        val row = db.downloadedVideoDao().getByAwemeId(work)!!
        assertTrue(row.filePath.endsWith("/作者_晚风.mp4"))
        assertTrue(dao.candidates(session,work).any { it.groupKey == excluded.groupKey && it.state == "EXCLUDED" })
        // 即使外部普通下载在另一次匹配前已经落库，观察复核页也要立即过滤遗留候选。
        dao.insertWorks(listOf(RecoveryWork(session,another)))
        dao.insert(excluded.copy(awemeId=another))
        assertEquals(another,dao.page(session,listOf("REVIEW"),0).first().single().awemeId)
        db.downloadedVideoDao().insert(row.copy(id=0,awemeId=another,filePath="其他路径",coverPath=""))
        assertTrue(dao.page(session,listOf("REVIEW"),0).first().isEmpty())
    }

    @Test fun retryUnmatchedUsesDownloadTopicRulesAndPreservesTheFullDescription(): Unit = runBlocking {
        val stem = "作者_上山 回家"
        file("videos/$stem.mp4","").writeBytes(video)
        val cover = flatCover(stem)
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val desc = "＃话题 上山 #散步 回家 #日落"
        val detail = listItem(work,3000).copy(desc = desc).listRecoveryDetail()!!
        val json = repo.gson.toJson(detail)
        dao.insertWorks(listOf(RecoveryWork(session,work,"SUCCESS", detailJson = json,detailHash = sha256(json),
            fetchedAt = System.currentTimeMillis(), authScopeHash = repo.scope())))
        dao.insert(RecoveryCandidate(session,work,"","{}","无本地对应","待人工绑定","REMOTE_ONLY"))
        repo.match(session)
        val choice = dao.candidates(session,work).single()
        assertEquals("READY",choice.state)
        assertEquals(cover,repo.gson.fromJson(choice.inputsJson,RecoveryInputs::class.java).cover)
        repo.review(choice,true)
        repo.match(session)
        val confirmed = dao.candidates(session,work).single()
        assertEquals("CONFIRMED",confirmed.state)
        repo.writer.commit(repo.writer.preview(listOf(confirmed)))
        assertEquals(desc,db.downloadedVideoDao().getByAwemeId(work)!!.desc)
        assertEquals(0,calls.get())
    }

    @Test fun twoWorksWithDifferentTopicsCannotClaimOneLegacyFileByName(): Unit = runBlocking {
        file("videos/作者_晚风（1）.mp4","").writeBytes(video)
        val cover = flatCover("作者_晚风（1）")
        flatCover("作者_晚风")
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        for (id in listOf(work,another)) {
            val detail = listItem(id,3000).copy(desc = "#话题$id 晚风").listRecoveryDetail()!!
            val json = repo.gson.toJson(detail)
            dao.insertWorks(listOf(RecoveryWork(session,id,"SUCCESS", detailJson = json,detailHash = sha256(json),
                fetchedAt = System.currentTimeMillis(),authScopeHash = repo.scope())))
        }
        repo.match(session)
        for (id in listOf(work,another)) {
            val choice = dao.candidates(session,id).single()
            assertEquals("REVIEW",choice.state)
            assertEquals(cover,repo.gson.fromJson(choice.inputsJson,RecoveryInputs::class.java).cover)
        }
        val excluded = dao.candidates(session,another).single()
        repo.review(excluded,false)
        repo.match(session)
        assertEquals("EXCLUDED",dao.candidates(session,another).single().state)
    }

    @Test fun sameDescriptionRestoresEachVideoWithItsOwnExactCoverAcrossPages(): Unit = runBlocking {
        val stem = "作者_晚风"
        val copy = "$stem（1）"
        file("videos/$stem.mp4", "").writeBytes(video)
        InstrumentationRegistry.getInstrumentation().context.assets.open("recovery-one-second.mp4").use {
            file("videos/$copy.mp4", "").writeBytes(it.readBytes())
        }
        val originalCover = flatCover(stem)
        val copyCover = flatCover(copy)
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val originalPath = "${RecoveryNames.root}/videos/$stem.mp4"
        val copyPath = "${RecoveryNames.root}/videos/$copy.mp4"
        // 模拟升级前保存的完整扫描及两条错选了编号封面的待复核记录。
        db.openHelper.writableDatabase.execSQL("UPDATE media_recovery_file SET groupKey=? WHERE logicalPath=?", arrayOf(copy,copyPath))
        val first = listItem(work, 3000)
        val second = listItem(another, 1000)
        for (item in listOf(first, second)) {
            val detail = item.listRecoveryDetail()!!
            val json = repo.gson.toJson(detail)
            dao.insertWorks(listOf(RecoveryWork(session, detail.awemeId, "SUCCESS", detailJson = json,
                detailHash = com.blitz.downloader.model.sha256(json), fetchedAt = System.currentTimeMillis(), authScopeHash = repo.scope())))
            for (path in listOf(originalPath,copyPath)) {
                val inputs = com.blitz.downloader.model.RecoveryInputs(path,listOf(path),copyCover)
                dao.insert(RecoveryCandidate(session, detail.awemeId, path, repo.gson.toJson(inputs),
                    "列表 · 收藏 · 历史文件名与画面", "画面证据不足", "REVIEW"))
            }
        }
        val wrong = dao.candidates(session,work).single { it.groupKey == originalPath }
        assertTrue(runCatching { repo.review(wrong,true) }.isFailure)
        val engine = ListPageRecovery.open(repo, session)
        val pages = listOf(second,first).map { LoadedRecoveryPage.capture(listOf(it), "收藏", repo.scope()) }
        val claims = engine.batchClaims(pages)
        for (page in pages) assertEquals(1, engine.process(page, {}, claims) { _, _ -> }.added)
        for ((id,paths) in mapOf(work to (originalPath to originalCover), another to (copyPath to copyCover))) {
            val row = db.downloadedVideoDao().getByAwemeId(id)!!
            assertEquals(paths.first,row.filePath)
            assertEquals(paths.second,row.coverPath)
        }
        assertEquals(1,engine.process(pages.first(), {}, claims) { _, _ -> }.existing)
        assertEquals(0,calls.get())
    }

    @Test fun ambiguousDurationsKeepEachCandidatePairedAndNeverBorrowANumberedCover(): Unit = runBlocking {
        val stem = "作者_晚风"
        val copy = "$stem (1)"
        file("videos/$stem.mp4", "").writeBytes(video)
        file("videos/$copy.mp4", "").writeBytes(video)
        val copyCover = flatCover(copy)
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val engine = ListPageRecovery.open(repo, session)
        val page = LoadedRecoveryPage.capture(listOf(listItem(work,3000),listItem(another,3000)), "喜欢", repo.scope())
        assertEquals(2,engine.process(page, {}) { _, _ -> }.review)
        for (id in listOf(work,another)) {
            val candidates = dao.candidates(session,id).map {
                repo.gson.fromJson(it.inputsJson,com.blitz.downloader.model.RecoveryInputs::class.java)
            }
            assertEquals(emptyList<String>(),candidates.single { it.main.endsWith("/$stem.mp4") }.coverOptions)
            assertEquals(copyCover,candidates.single { it.main.endsWith("/$copy.mp4") }.cover)
        }
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
    }

    @Test fun knownOwnerOfOriginalLeavesOnlyTheNumberedPairAvailable(): Unit = runBlocking {
        val stem = "作者_晚风"
        val numbered = "$stem (1)"
        for (name in listOf(stem, numbered)) file("videos/$name.mp4","").writeBytes(video)
        val original = DownloadedVideoEntity(awemeId = work, userName = "作者", downloadType = "like",
            filePath = "${RecoveryNames.root}/videos/$stem.mp4", coverPath = flatCover(stem))
        val numberedCover = flatCover(numbered)
        db.downloadedVideoDao().insert(original)
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val engine = ListPageRecovery.open(repo, session)
        val page = LoadedRecoveryPage.capture(listOf(listItem(another,3000),listItem(work,3000)), "喜欢", repo.scope())
        assertEquals(RecoveryPageTotals(added = 1,existing = 1),engine.process(page,{}) { _, _ -> })
        val row = db.downloadedVideoDao().getByAwemeId(another)!!
        assertEquals("${RecoveryNames.root}/videos/$numbered.mp4",row.filePath)
        assertEquals(numberedCover,row.coverPath)
        assertEquals(original.coverPath,db.downloadedVideoDao().getByAwemeId(work)!!.coverPath)
    }

    @Test fun competingWorkOnALaterSubmittedPagePreventsPrematureWrite(): Unit = runBlocking {
        file("videos/作者_晚风.mp4", "").writeBytes(video)
        flatCover("作者_晚风")
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val engine = ListPageRecovery.open(repo, session)
        val pages = listOf(work,another).map { LoadedRecoveryPage.capture(listOf(listItem(it,3000)), "喜欢", repo.scope()) }
        val claims = engine.batchClaims(pages)
        for (page in pages) assertEquals(1, engine.process(page, {}, claims) { _, _ -> }.review)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
    }

    @Test fun ambiguousCoversCanBeSelectedAndPageAuthorizationCanBeRevoked(): Unit = runBlocking {
        val stem = "作者_$work"
        file("videos/$stem.mp4","").writeBytes(video)
        val image = android.graphics.Bitmap.createBitmap(32, 32, android.graphics.Bitmap.Config.ARGB_8888)
        listOf("$stem.jpg", "$stem.png", "$stem (1).png").forEach { name ->
            file("covers/$name","").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        }
        image.recycle()
        file("videos/作者_$another.mp4","").writeBytes(video)
        val item = com.google.gson.Gson().fromJson(
            """{"aweme_id":"$work","author":{"nickname":"作者","sec_uid":"fixture"},"create_time":1600000000,"video":{"duration":3000}}""",
            com.blitz.downloader.api.AwemeItem::class.java)
        repo.scan()
        val session = dao.lastCompleteScan()!!.sessionId
        val engine = ListPageRecovery.open(repo, session)
        var authorized = true
        val attempt = runCatching {
            engine.process(LoadedRecoveryPage.capture(listOf(item,item.copy(awemeId = another)), "喜欢", repo.scope()), { check(authorized) }) { _, writing ->
                if (writing) authorized = false
            }
        }
        assertTrue(attempt.isFailure)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
        val review = dao.candidates(session,work).single()
        assertEquals("REVIEW",review.state)
        val inputs = repo.gson.fromJson(review.inputsJson,com.blitz.downloader.model.RecoveryInputs::class.java)
        val options = requireNotNull(inputs.coverOptions)
        assertEquals(setOf("$stem.jpg", "$stem.png"), options.map { it.substringAfterLast('/') }.toSet())
        val chosen = options.last()
        repo.review(review,true,inputs.copy(cover = chosen))
        repo.writer.commit(repo.writer.preview(dao.candidates(session,work)))
        assertEquals(chosen,db.downloadedVideoDao().getByAwemeId(work)!!.coverPath)
        val retry = engine.process(LoadedRecoveryPage.capture(listOf(item,item.copy(awemeId = another)), "收藏", repo.scope()), {}) { _, _ -> }
        assertEquals(RecoveryPageTotals(added = 1,existing = 1),retry)
        assertEquals("",db.downloadedVideoDao().getByAwemeId(another)!!.coverPath)
    }

    @Test fun backupAndCommitSurviveReopen(): Unit = runBlocking {
        val preview = prepare(work)
        repo.writer.commit(preview)
        val b = dao.batch(preview.parts.single())!!
        assertEquals("COMMITTED",b.state)
        assertEquals(1,b.inserted)
        val snapshot = File(storage,b.backupLocator + "/blitz_downloader.db")
        val verified = DatabaseSnapshot.validate(snapshot)
        assertEquals(0L,verified.counts["downloaded_videos"])
        assertEquals(9,verified.counts.keys.count { it.startsWith("media_recovery_") })
        assertEquals(0L, verified.counts["media_recovery_author_alias"])
        assertTrue(File(snapshot.parentFile,"recovery-manifest.json").isFile)
        assertEquals(dao.items(b.batchId).single().rowId,dao.provenance(work)!!.videoRowId)
        repo.writer.commit(preview)
        assertEquals(1,db.downloadedVideoDao().getAll().size)
        assertTrue(db.videoTagDao().getTagsWithCount().isEmpty())
        assertEquals(0,db.videoTagFeedbackDao().countAll())
        assertArrayEquals(video,File(root,"videos/作者_描述_${work}.mp4").readBytes())
        val restored = db.downloadedVideoDao().getAll().single()
        val export = com.blitz.downloader.download.MediaExportManager.resolveExportFiles(listOf(restored),repo).single()
        assertArrayEquals(video,export.open().use { it.readBytes() })
        assertEquals(video.size.toLong(),export.length())
        assertTrue(access.videoSize(restored.filePath)!!.width > 0)
        db.videoTagDao().insert(VideoTagEntity(awemeId = work,tagName = "恢复后添加"))
        db.downloadedVideoDao().incrementTagEditCount(listOf(work))
        assertEquals(listOf("恢复后添加"),db.videoTagDao().getTagsForVideo(work))
        assertEquals(1,db.downloadedVideoDao().getByAwemeId(work)!!.tagEditCount)
        AppDatabase.open(app,"workflow-$token.db").let { reopened ->
            try { assertEquals("COMMITTED",reopened.mediaRecoveryDao().batch(b.batchId)?.state) } finally { reopened.close() }
        }
    }

    @Test fun changedContentsAndFailedBackupStopAllWrites(): Unit = runBlocking {
        val preview = prepare(work)
        val f = File(root,"videos/作者_描述_${work}.mp4")
        val old = f.readBytes()
        val time = f.lastModified()
        f.writeBytes(old.reversedArray())
        f.setLastModified(time)
        assertTrue(runCatching { repo.writer.commit(preview) }.isFailure)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
        assertEquals("STALE",dao.candidates(preview.session,work).single().state)
        assertEquals("STALE",dao.items(preview.parts.single()).single().state)
        f.writeBytes(old)
        f.setLastModified(time)
        repo.review(dao.candidates(preview.session,work).single(),true)
        val retry = repo.writer.preview(dao.candidates(preview.session,work))
        file("recovery-backups","阻止创建备份目录")
        assertTrue(runCatching { repo.writer.commit(retry) }.isFailure)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
        assertEquals("PENDING",dao.items(retry.parts.single()).single().state)
    }

    @Test fun failureOnSecondInsertRollsBackLedgerAndFirstRow(): Unit = runBlocking {
        val preview = prepare(work,another)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fixture_abort BEFORE INSERT ON media_recovery_record WHEN NEW.awemeId='$another' BEGIN SELECT RAISE(ABORT,'fixture'); END")
        assertTrue(runCatching { repo.writer.commit(preview) }.isFailure)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
        assertNull(dao.provenance(work))
        assertEquals(listOf("PENDING","FAILED"),dao.items(preview.parts.single()).map { it.state })
        assertEquals("FAILED",dao.batch(preview.parts.single())!!.state)
    }

    @Test fun interruptedScanKeepsPublishedGenerationAndUncertainPaths(): Unit = runBlocking {
        file("videos/作者_${work}.mp4","sample")
        file("covers/evidence/${work}_evidence_0.jpg","frame")
        file("videos/.nomedia","")
        file("videos/未知文件名.mp4","other")
        file("videos/ignored.txt","ignore")
        val outside = File(storage,"outside.mp4").also { it.writeText("outside") }
        android.system.Os.symlink(outside.path,File(root,"videos/link.mp4").path)
        repo.scan()
        val good = dao.lastCompleteScan()!!
        assertEquals(3,good.fileCount)
        assertEquals(1,dao.works(good.sessionId).size)
        assertTrue(dao.files(good.sessionId).any { it.kind == "EVIDENCE" })
        assertFalse(access.definitelyMissing(RecoveryNames.root + "/videos/link.mp4"))
        assertFalse(access.definitelyMissing(RecoveryNames.root + "/unknown/abc.mp4"))
        assertTrue(access.definitelyMissing(RecoveryNames.root + "/videos/missing.mp4"))
        assertTrue(root.renameTo(File(storage,"fixture-hidden")))
        assertTrue(runCatching { repo.scan() }.isFailure)
        assertEquals(good.sessionId,dao.lastCompleteScan()!!.sessionId)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
    }

    @Test fun duplicateAtWriteAndProcessRestartOnlyChangeStaging(): Unit = runBlocking {
        val preview = prepare(work)
        val original = DownloadedVideoEntity(awemeId = work,downloadType = "post",userName = "其他",tagEditCount = 3)
        val row = db.downloadedVideoDao().insert(original)
        repo.writer.commit(preview)
        assertEquals(original.copy(id=row),db.downloadedVideoDao().getByAwemeId(work))
        val batch = dao.batch(preview.parts.single())!!
        assertEquals(1,batch.skipped)
        assertTrue(batch.backupLocator.isEmpty())
        val session = dao.session(preview.session)!!
        dao.update(session.copy(state = "FETCHING"))
        val reopened = MediaRecoveryRepository(db,access,RecoveryDetailFetcher(client),repo.backups,
            app.databaseBackupCoordinator.maintenance, cookie = { "sessionid=fixture" })
        reopened.initialize()
        assertEquals("INTERRUPTED",dao.session(session.sessionId)!!.state)
        assertEquals("COMMITTED",dao.batch(batch.batchId)!!.state)
        assertEquals(1,calls.get())
        reopened.query(session.sessionId)
        assertEquals(1,calls.get())
    }

    @Test fun queuePacesRetriesAndStopsOnRateLimit(): Unit = runBlocking {
        suspend fun run(status: Int): Pair<RecoverySession,List<Long>> {
            listOf(work,another,"7390000000000000003","7390000000000000004").forEach { file("videos/f_${it}.mp4","f") }
            val starts = java.util.Collections.synchronizedList(mutableListOf<Long>())
            val gate = java.util.concurrent.atomic.AtomicInteger(0)
            val transport = OkHttpClient.Builder().addInterceptor { chain ->
                starts += SystemClock.elapsedRealtime()
                val n = gate.incrementAndGet()
                val code = if (status == 429 || n == 1) status else 404
                Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(code).message("mock")
                    .header("Retry-After","60").body("{}".toResponseBody("application/json".toMediaType())).build()
            }.build()
            val repository = MediaRecoveryRepository(db,access,RecoveryDetailFetcher(transport),repo.backups,
                app.databaseBackupCoordinator.maintenance, cookie = { "sessionid=fixture" })
            repository.scan()
            val id = dao.latest().first()!!.sessionId
            repository.query(id)
            return dao.session(id)!! to starts
        }
        val retry = run(503)
        assertEquals(5,retry.second.size)
        assertTrue(retry.second.zipWithNext().all { (a,b) -> b-a >= 930 })
        val limited = run(429)
        assertEquals("RATE_LIMITED",limited.first.state)
        assertEquals(1,limited.second.size)
        assertTrue(limited.first.retryAfter > System.currentTimeMillis())
        assertTrue(runCatching { repo.query(limited.first.sessionId) }.isFailure)
    }

    @Test fun visualTiesAndAlbumHolesRequireReview(): Unit = runBlocking {
        file("videos/合成甲.mp4","").writeBytes(video)
        file("videos/合成乙.mp4","").writeBytes(video)
        val sample = android.graphics.Bitmap.createBitmap(32,24,android.graphics.Bitmap.Config.ARGB_8888)
        for (x in 0 until 32) for (y in 0 until 24) sample.setPixel(x,y,android.graphics.Color.rgb(x*8,y*10,120))
        for (path in listOf("covers/合成甲.jpg","covers/合成乙.jpg","covers/evidence/${work}_evidence_0.jpg",
            "images/图集_${another}_01.jpg","images/图集_${another}_03.jpg")) {
            file(path,"").outputStream().use { sample.compress(android.graphics.Bitmap.CompressFormat.JPEG,90,it) }
        }
        sample.recycle()
        file("images/图集_${another}_03.mp4","").writeBytes(video)
        repo.scan()
        val session = dao.latest().first()!!
        val files = dao.files(session.sessionId)
        val matcher = MediaRecoveryMatcher(access,files)
        val detail = com.blitz.downloader.model.RecoveryDetail(work,"video","合成","fixture","描述",12345,1000,0,0)
        val tied = matcher.choices(detail)
        assertTrue(tied.isNotEmpty())
        assertTrue(tied.all { it.state == "REVIEW" })
        assertFalse(tied.any { it.state == "CONFIRMED" })
        val album = matcher.choices(detail.copy(awemeId = another,mediaType = "image")).single()
        assertEquals("REVIEW",album.state)
        assertEquals(3,album.inputs.members.size)
        assertTrue(album.inputs.main.endsWith("_01.jpg"))
        assertTrue(album.inputs.members.last().endsWith("_03.mp4"))
        val workRow = dao.work(session.sessionId,another)!!
        val json = repo.gson.toJson(detail.copy(awemeId=another,mediaType="image"))
        dao.update(workRow.copy(state="SUCCESS",detailJson=json,detailHash=com.blitz.downloader.model.sha256(json),
            authScopeHash=repo.scope(),fetchedAt=System.currentTimeMillis()))
        repo.match(session.sessionId)
        val pick = dao.candidates(session.sessionId,another).single()
        val members = album.inputs.members.filter { it.contains("_03.") }
        val chosen = album.inputs.copy(main=members.first(),members=members,cover=members.first())
        repo.review(pick,true,chosen)
        val preview = repo.writer.preview(dao.candidates(session.sessionId,another))
        repo.writer.commit(preview)
        val saved = db.downloadedVideoDao().getByAwemeId(another)!!
        assertTrue(saved.hasLivePhoto)
        assertEquals(chosen.main,saved.filePath)
        assertTrue(File(storage,album.inputs.main).isFile)
        val exported = com.blitz.downloader.download.MediaExportManager.resolveExportFiles(listOf(saved),repo)
        assertEquals(members.map { it.substringAfterLast('/') },exported.map { it.entryName })
        assertTrue(matcher.choices(detail.copy(awemeId="7390000000000000009")).isEmpty())
    }

    @Test fun cacheAuthAndPermissionChangesRequireFreshConfirmation(): Unit = runBlocking {
        val preview = prepare(work)
        repo.query(preview.session)
        assertEquals(1,calls.get())
        val daoWork = dao.work(preview.session,work)!!
        dao.update(daoWork.copy(fetchedAt = daoWork.fetchedAt - 86400001L))
        assertTrue(runCatching { repo.writer.commit(preview) }.isFailure)
        repo.query(preview.session)
        assertEquals(2,calls.get())
        assertTrue(dao.candidates(preview.session,work).none { it.state == "CONFIRMED" })
        repo.review(dao.candidates(preview.session,work).single(),true)
        val attempt = repo.writer.preview(dao.candidates(preview.session,work))
        val prefs = app.getSharedPreferences("media_recovery",0)
        prefs.edit().putLong("tree_revision",access.authorizationRevision + 1).commit()
        assertTrue(runCatching { repo.writer.commit(attempt) }.isFailure)
        val changedAccount = MediaRecoveryRepository(db,access,RecoveryDetailFetcher(client),repo.backups,
            app.databaseBackupCoordinator.maintenance,cookie = { "sessionid=second-fixture" })
        changedAccount.query(preview.session)
        assertEquals(3,calls.get())
        assertTrue(dao.candidates(preview.session,work).none { it.state == "CONFIRMED" })
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
    }

    @Test fun frozenBatchesKeepEarlierCommitAndReconcilePublishedBackup(): Unit = runBlocking {
        val ids = (0..50).map { (7390000000000000000L + it).toString() }
        ids.forEach { id -> file("videos/合成_${id}.mp4","").writeBytes(video) }
        repo.scan()
        val s = dao.lastCompleteScan()!!
        db.withTransaction {
            for (id in ids) {
                val work = dao.work(s.sessionId,id)!!
                val dto = com.blitz.downloader.model.RecoveryDetail(id,"video","合成","fixture","",12345,3000,0,0)
                val json = repo.gson.toJson(dto)
                dao.update(work.copy(state = "SUCCESS",detailJson = json,detailHash = com.blitz.downloader.model.sha256(json),
                    authScopeHash = repo.scope(),fetchedAt = System.currentTimeMillis()))
            }
        }
        repo.match(s.sessionId)
        ids.forEach { id -> repo.review(dao.candidates(s.sessionId,id).single(),true) }
        val selected = dao.pendingConfirmed(s.sessionId).first()
        assertEquals(ids, selected.map { it.awemeId })
        val plan = repo.writer.preview(selected)
        assertEquals(listOf(50,1),plan.parts.map { dao.items(it).size })
        val second = dao.batch(plan.parts.last())!!
        file("recovery-backups/${second.operationId}/${second.batchId}","已存在的同名文件")
        assertTrue(runCatching { repo.writer.commit(plan) }.isFailure)
        val first = dao.batch(plan.parts.first())!!
        assertEquals(50,first.inserted)
        assertEquals(50,db.downloadedVideoDao().getAll().size)
        assertEquals("PENDING",dao.items(second.batchId).single().state)
        val remaining = dao.pendingConfirmed(s.sessionId).first()
        assertEquals(listOf(ids.last()),remaining.map { it.awemeId })
        val next = repo.writer.preview(remaining)
        repo.writer.commit(next)
        assertEquals(51,db.downloadedVideoDao().getAll().size)
        val audit = dao.batch(next.parts.single())!!
        val orphan = audit.copy(batchId = "orphan-" + audit.batchId,operationId = "orphan-operation",state = "BACKING_UP",
            backupLocator = "",backupSha256 = "",verifiedAt = 0)
        dao.insert(orphan)
        val backup = repo.backups.publish(orphan)
        val reopened = MediaRecoveryRepository(db,access,RecoveryDetailFetcher(client),repo.backups,app.databaseBackupCoordinator.maintenance)
        reopened.initialize()
        assertEquals("INTERRUPTED",dao.batch(orphan.batchId)!!.state)
        assertEquals(backup.manifest.sha256,dao.batch(orphan.batchId)!!.backupSha256)
        assertEquals(51,db.downloadedVideoDao().getAll().size)
    }

    @Test fun directIdRequiresMatchingTypeAndDuration() = runBlocking {
        file("videos/作者_${work}.mp4","").writeBytes(video)
        repo.scan()
        val matcher = MediaRecoveryMatcher(access,dao.files(dao.lastCompleteScan()!!.sessionId))
        val detail = com.blitz.downloader.model.RecoveryDetail(work,"video","合成","fixture","",12345,3000,0,0)
        assertEquals("READY",matcher.choices(detail).single().state)
        assertEquals("REVIEW",matcher.choices(detail.copy(mediaType = "image")).single().state)
        assertEquals("REVIEW",matcher.choices(detail.copy(durationMs = 60000)).single().state)
    }

    @Test fun newCopyAfterPreviewInvalidatesFrozenSelection(): Unit = runBlocking {
        val preview = prepare(work)
        file("videos/另一个副本_${work}.mp4","").writeBytes(video)
        assertTrue(runCatching { repo.writer.commit(preview) }.isFailure)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
        assertEquals("STALE",dao.items(preview.parts.single()).single().state)
        assertEquals("STALE",dao.candidates(preview.session,work).single().state)
    }

    @Test fun movedMediaAfterPreviewRemainsUnwritten(): Unit = runBlocking {
        val plan = prepare(work)
        val media = File(root,"videos/作者_描述_${work}.mp4")
        val moved = File(storage,"moved-fixture.mp4")
        assertTrue(media.renameTo(moved))
        assertTrue(runCatching { repo.writer.commit(plan) }.isFailure)
        assertEquals("STALE",dao.items(plan.parts.single()).single().state)
        assertTrue(db.downloadedVideoDao().getAll().isEmpty())
        assertArrayEquals(video,moved.readBytes())
    }

    @Test fun nearScaleScan(): Unit = runBlocking {
        val begin = SystemClock.elapsedRealtime()
        repeat(2500) { i -> file("videos/fixture_${7390000000000000000L + i%1200} ($i).mp4","video-$i") }
        repeat(3300) { i -> file("covers/evidence/${7390000000000000000L + i%1200}_evidence_${i/1200}.jpg","frame-$i") }
        File(root,"videos/fixture_7390000000000000000 (0).mp4").writeBytes(video)
        val peak = java.util.concurrent.atomic.AtomicLong(Debug.getPss())
        val sampler = launch(Dispatchers.Default) {
            while (isActive) {
                peak.set(maxOf(peak.get(),Debug.getPss()))
                delay(100)
            }
        }
        val start = SystemClock.elapsedRealtime()
        repo.scan()
        val finish = SystemClock.elapsedRealtime()
        val session = dao.latest().first()!!
        assertEquals(5800,session.fileCount)
        assertEquals(1200,dao.works(session.sessionId).size)
        assertEquals(0,calls.get())
        val works = dao.works(session.sessionId)
        db.withTransaction {
            works.forEach { w ->
                val detail = com.blitz.downloader.model.RecoveryDetail(w.awemeId,"video","合成作者","fixture","合成描述",12345,1000,0,0)
                val json = repo.gson.toJson(detail)
                dao.update(w.copy(state = "SUCCESS",detailJson = json,detailHash = com.blitz.downloader.model.sha256(json),
                    authScopeHash = repo.scope(),fetchedAt = System.currentTimeMillis()))
            }
        }
        val matchStart = SystemClock.elapsedRealtime()
        repo.match(session.sessionId)
        val matchEnd = SystemClock.elapsedRealtime()
        val first = works.first()
        val alternatives = dao.candidates(session.sessionId,first.awemeId)
        assertTrue(alternatives.size > 1 && alternatives.all { it.state == "REVIEW" })
        val pick = alternatives.first()
        repo.review(pick,true)
        val preview = repo.writer.preview(dao.candidates(session.sessionId,first.awemeId).filter { it.state == "CONFIRMED" })
        val writeStart = SystemClock.elapsedRealtime()
        repo.writer.commit(preview)
        val writeEnd = SystemClock.elapsedRealtime()
        sampler.cancelAndJoin()
        val bytes = dao.batch(preview.parts.single())!!.backupSize
        val stats = android.os.Bundle().apply {
            putString("stream","\n建样 ${start-begin} ms，5800 文件扫描 ${finish-start} ms，1200 作品匹配 ${matchEnd-matchStart} ms，单条备份写回 ${writeEnd-writeStart} ms，备份 $bytes B，采样峰值 PSS ${peak.get()} KiB\n")
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0,stats)
    }
}
