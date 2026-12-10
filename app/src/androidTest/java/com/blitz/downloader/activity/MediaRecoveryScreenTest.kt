package com.blitz.downloader.activity

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.R
import com.blitz.downloader.viewmodel.ListDownloadViewModel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import com.blitz.downloader.data.db.RecoveryAuthor
import com.blitz.downloader.data.db.RecoveryCandidate
import com.blitz.downloader.data.db.RecoveryWork
import com.blitz.downloader.model.RecoveryInputs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class MediaRecoveryScreenTest {
    @get:Rule val screen = createAndroidComposeRule<MediaRecoveryActivity>()

    @Test fun unmatchedImagesRestoreAsOneOfflineAlbumInBothOrders() {
        val app = screen.activity.application as com.blitz.downloader.RecoveryValidationApp
        val prefix = "图集作者_相册" + System.nanoTime().toString().takeLast(8)
        val folder = "Download/bDouyin/images/"
        val first = "$folder${prefix}_2.png"
        val second = "$folder${prefix}_10.png"
        val live = "$folder${prefix}_10.mp4"
        val recordId = com.blitz.downloader.data.localFileId(first)
        val list = screen.onNode(hasScrollToIndexAction())
        val dao = app.database.mediaRecoveryDao()
        fun open(path: String) {
            val tag = "recover-album-$path"
            list.performScrollToNode(hasTestTag(tag))
            screen.onNodeWithTag(tag).performClick()
            screen.waitUntil(10000) { screen.onAllNodesWithText("备份并恢复图集").fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithText("2 张图片 · 1 个实况视频，将写入为一条图集。").assertExists()
        }
        try {
            File(app.fixture, folder).mkdirs()
            val bitmap = android.graphics.Bitmap.createBitmap(16, 12, android.graphics.Bitmap.Config.ARGB_8888)
            for (path in listOf(first, second)) File(app.fixture, path).outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
            InstrumentationRegistry.getInstrumentation().context.assets.open("video-tap.mp4").use { input ->
                File(app.fixture, live).outputStream().use(input::copyTo)
            }
            val session = runBlocking { app.mediaRecovery.scan(); dao.lastCompleteScan()!!.sessionId }
            val requests = app.requests.get()
            list.performScrollToNode(hasText("未匹配"))
            screen.onNodeWithText("未匹配").performClick()
            list.performScrollToNode(hasText("图集作者 · 未匹配图片 2 张"))
            open(second)
            screen.onNodeWithText("预览整组图片").performClick()
            var viewed = false
            screen.waitUntil(10000) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<ImageViewerActivity>().firstOrNull()?.let { viewer ->
                            assertEquals(listOf(first, second, live), viewer.intent.getStringArrayListExtra(ImageViewerActivity.EXTRA_MEMBERS))
                            viewer.finish()
                            viewed = true
                        }
                }
                viewed
            }
            screen.onNodeWithText("取消").performClick()
            assertNull(runBlocking { dao.work(session, recordId) })
            list.performScrollToNode(hasText("原顺序"))
            screen.onNodeWithText("原顺序").performClick()
            open(first)
            screen.onNodeWithText("备份并恢复图集").performClick()
            screen.waitUntil(25000) { runBlocking { dao.provenance(recordId) != null } }
            runBlocking {
                val row = app.database.downloadedVideoDao().getByAwemeId(recordId)!!
                assertEquals("image", row.mediaType)
                assertEquals("图集作者", row.userName)
                assertEquals(first, row.filePath)
                assertEquals(first, row.coverPath)
                assertTrue(row.hasLivePhoto)
                val record = dao.provenance(recordId)!!
                assertEquals(listOf(first, second, live), app.mediaRecovery.gson.fromJson(record.inputsJson, RecoveryInputs::class.java).members)
                assertTrue(dao.batch(record.batchId)!!.backupLocator.isNotBlank())
                assertTrue(dao.unboundPaths(session).first().none { it.logicalPath in setOf(first, second) })
            }
            assertEquals(requests, app.requests.get())
        } finally {
            listOf(first, second, live).forEach { File(app.fixture, it).delete() }
        }
    }

    @Test fun unmatchedVideoWithoutWorkIdPlaysInBothOrders() {
        val app = screen.activity.application as com.blitz.downloader.RecoveryValidationApp
        val instrument = InstrumentationRegistry.getInstrumentation()
        val path = "Download/bDouyin/videos/测试作者_无编号的本地作品.mp4"
        val video = File(app.fixture, path)
        val list = screen.onNode(hasScrollToIndexAction())
        fun clickRow(text: String) {
            list.performScrollToNode(hasText(text))
            screen.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
        }
        fun playAndReturn() {
            clickRow("播放视频 · ${video.name}")
            var played = false
            screen.waitUntil(15000) {
                instrument.runOnMainSync {
                    val player = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<VideoPlayerActivity>().firstOrNull()
                    if (player != null && player.findViewById<android.widget.SeekBar>(R.id.seekBar).progress > 0) {
                        assertEquals(path, player.intent.getStringExtra(VideoPlayerActivity.EXTRA_FILE_PATH))
                        player.finish()
                        played = true
                    }
                }
                played
            }
        }
        try {
            video.parentFile!!.mkdirs()
            instrument.context.assets.open("video-tap.mp4").use { input -> video.outputStream().use(input::copyTo) }
            val session = runBlocking {
                app.mediaRecovery.scan()
                app.mediaRecovery.dao.lastCompleteScan()!!.sessionId
            }
            val requests = app.requests.get()
            clickRow("未匹配")
            playAndReturn()
            clickRow("原顺序")
            playAndReturn()
            clickRow("补充链接")
            screen.onNodeWithText("作品 ID 或抖音作品链接").assertExists()
            screen.onNodeWithText("取消").performClick()
            assertTrue(runBlocking { app.mediaRecovery.dao.unboundPaths(session).first().any { it.logicalPath == path } })
            assertEquals(requests, app.requests.get())
        } finally {
            video.delete()
        }
    }

    @Test fun unmatchedDeletionRequiresConfirmationInBothOrders() {
        val app = screen.activity.application as com.blitz.downloader.RecoveryValidationApp
        val dao = app.database.mediaRecoveryDao()
        val path = "Download/bDouyin/videos/测试作者_重复（1）.mp4"
        val file = File(app.fixture, path).also { it.parentFile!!.mkdirs(); it.writeText("合成重复作品") }
        val remote = "remote-" + System.nanoTime()
        val list = screen.onNode(hasScrollToIndexAction())
        fun delete(key: String) {
            val tag = "delete-unmatched-$key"
            list.performScrollToNode(hasTestTag(tag))
            screen.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
        }
        try {
            val session = runBlocking {
                app.mediaRecovery.scan()
                dao.lastCompleteScan()!!.sessionId.also { id ->
                    dao.insertWorks(listOf(RecoveryWork(id, remote)))
                    dao.insert(RecoveryCandidate(id, remote, "", "{}", "", "", "REMOTE_ONLY"))
                }
            }
            list.performScrollToNode(hasText("未匹配"))
            screen.onNodeWithText("未匹配").performClick()
            fun openFilePrompt() {
                delete(path)
                screen.waitUntil(20000) { screen.onAllNodesWithText("确认永久删除").fetchSemanticsNodes().isNotEmpty() }
                screen.onNodeWithText(path).assertExists()
                screen.onNodeWithText("播放视频核对").assertExists()
            }
            openFilePrompt()
            screen.onNodeWithText("取消").performClick()
            assertTrue(file.isFile)
            assertNotNull(runBlocking { dao.file(session, path) })
            openFilePrompt()
            screen.onNodeWithText("确认永久删除").performClick()
            screen.waitUntil(20000) { runBlocking { dao.file(session, path) == null } }
            assertFalse(file.exists())
            list.performScrollToNode(hasText("原顺序"))
            screen.onNodeWithText("原顺序").performClick()
            delete(remote)
            screen.onNodeWithText("作品 ID · $remote").assertExists()
            screen.onNodeWithText("确认移除记录").performClick()
            screen.waitUntil(20000) { runBlocking { dao.work(session, remote) == null } }
            assertEquals(0, runBlocking { dao.unmatchedCounts(session).first().remoteWorks })
        } finally { file.delete() }
    }

    @Test fun unmatchedTabShowsAuthorCountAndCanReturnToOriginalOrder() {
        val app = screen.activity.application as com.blitz.downloader.RecoveryValidationApp
        val files = ((1..51).map { "排序作者_作品$it.mp4" } + "小作者_一.mp4").map { name ->
            File(app.fixture, "${com.blitz.downloader.model.RecoveryNames.root}/videos/$name")
        }
        try {
            for (file in files) { file.parentFile!!.mkdirs(); file.writeText("排序样例") }
            val dao = app.database.mediaRecoveryDao()
            val session = runBlocking {
                app.mediaRecovery.scan()
                dao.lastCompleteScan()!!.sessionId.also { id ->
                    dao.insertWorks(listOf(RecoveryWork(id, "fixture-remote")))
                    dao.insert(RecoveryCandidate(id, "fixture-remote", "", "{}", "", "", "REMOTE_ONLY"))
                }
            }
            fun assertSummary(total: Int, local: Int, remote: Int) {
                val summary = "未匹配共 $total 项 · 本地文件 $local 个 · 仅远端作品 $remote 个"
                screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(summary))
                screen.onNodeWithText(summary).assertExists()
            }
            assertSummary(53, 52, 1)
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("未匹配"))
            screen.onNodeWithText("未匹配").performClick()
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("待关联库内作者 2 位"))
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("排序作者 · 未匹配视频 51 个"))
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("原顺序"))
            screen.onNodeWithText("原顺序").performClick()
            screen.onNodeWithText("原顺序").assertIsSelected()
            runBlocking {
                val file = dao.unboundPaths(session).first().first()
                dao.markReferenced(session, listOf(file.logicalPath))
                val inputs = RecoveryInputs(file.logicalPath, listOf(file.logicalPath))
                dao.insert(RecoveryCandidate(session, "fixture-remote", file.logicalPath,
                    app.mediaRecovery.gson.toJson(inputs), "", "", "CONFIRMED"))
            }
            assertSummary(51, 51, 0)
        } finally { files.forEach { it.delete() } }
    }

    @Test fun authorButtonPreviewsCancelsAndWritesTheGroup() {
        val app = screen.activity.application as com.blitz.downloader.RecoveryValidationApp
        val author = "手动确认作者" + System.nanoTime().toString().takeLast(8)
        val folder = com.blitz.downloader.model.RecoveryNames.root
        val name = "${author}_本地作品.mp4"
        val file = File(app.fixture, "$folder/videos/$name")
        file.parentFile!!.mkdirs()
        InstrumentationRegistry.getInstrumentation().context.assets.open("video-tap.mp4").use { input ->
            file.outputStream().use(input::copyTo)
        }
        val recordId = com.blitz.downloader.data.localFileId("$folder/videos/$name")
        fun row() = runBlocking { app.database.downloadedVideoDao().getByAwemeId(recordId) }
        fun openPlan() {
            val tag = "recover-author-$author"
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag))
            screen.onNodeWithTag(tag).performClick()
            screen.waitUntil(10000) { screen.onAllNodesWithText("确认写入（1）").fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithText(name).assertExists()
        }
        try {
            runBlocking { app.mediaRecovery.scan() }
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("未匹配"))
            screen.onNodeWithText("未匹配").performClick()
            openPlan()
            screen.onNodeWithText("取消").performClick()
            assertNull(row())
            openPlan()
            screen.onNodeWithText("确认写入（1）").performClick()
            screen.waitUntil(20000) { row() != null }
            assertEquals(author, row()!!.userName)
            screen.waitUntil(10000) { !com.blitz.downloader.service.MediaRecoveryService.running.value }
        } finally { file.delete() }
    }

    @Test fun clickingOldNameSelectsSearchableAuthorAndCanUnlink() {
        val app = screen.activity.application as com.blitz.downloader.RecoveryValidationApp
        val dao = app.database.mediaRecoveryDao()
        val token = System.nanoTime().toString()
        val oldName = "旧昵称$token"
        val chosen = RecoveryAuthor("新昵称$token", "second-$token")
        val other = chosen.copy(secUserId = "first-$token")
        val nicknameOnly = RecoveryAuthor("仅昵称$token", "")
        val file = File(app.fixture, "${com.blitz.downloader.model.RecoveryNames.root}/videos/${oldName}_作品.mp4")
        file.parentFile!!.mkdirs()
        file.writeText("分组测试")
        fun open() {
            val tag = "link-author-$oldName"
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag))
            screen.onNodeWithTag(tag).performClick()
        }
        fun alias() = runBlocking { dao.authorAliases().first().find { it.fileAuthor == oldName } }
        val vm = screen.runOnIdle {
            androidx.lifecycle.ViewModelProvider(screen.activity)[com.blitz.downloader.viewmodel.MediaRecoveryViewModel::class.java]
        }
        fun awaitAlias(id: String?) {
            screen.waitUntil(20000) {
                assertTrue(vm.error.value, vm.error.value.isEmpty())
                alias()?.secUserId == id
            }
        }
        try {
            runBlocking { dao.rememberAuthors(listOf(chosen, other, nicknameOnly)); app.mediaRecovery.scan() }
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("未匹配"))
            screen.onNodeWithText("未匹配").performClick()
            val posts = "author-posts-$oldName"
            open()
            screen.onNodeWithText("关闭").performClick()
            assertNull(alias())
            open()
            screen.onNodeWithText("搜索昵称或作者 ID").performTextInput(chosen.nickname)
            screen.onNodeWithText(other.secUserId).assertExists()
            screen.onNodeWithText(chosen.secUserId).performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            awaitAlias(chosen.secUserId)
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(posts))
            screen.onNodeWithTag(posts).performClick()
            onView(withId(R.id.etUrlInput)).check(matches(withText(ListDownloadViewModel.authorPostsUrl(chosen.secUserId))))
            screen.waitUntil(30000) { app.lastPostsAuthor == chosen.secUserId }
            onView(withContentDescription("返回恢复页")).perform(click())
            screen.waitUntil(30000) { screen.activityRule.scenario.state == androidx.lifecycle.Lifecycle.State.RESUMED }
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(posts))
            screen.onNodeWithTag(posts).assertIsDisplayed()
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("待关联库内作者 0 位"))
            open()
            screen.onNodeWithText("搜索昵称或作者 ID").performTextInput(nicknameOnly.nickname)
            screen.onNodeWithText("仅昵称，可按作者恢复").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
            awaitAlias("")
            screen.onNodeWithTag(posts).assertDoesNotExist()
            open()
            screen.onNodeWithText("解除关联").performClick()
            awaitAlias(null)
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("待关联库内作者 1 位"))
        } finally { file.delete() }
    }

    @Test fun openingRotationAndHistoryHaveNoBusinessSideEffects() {
        val app = screen.activity.application as BlitzApp
        val before = runBlocking { app.database.downloadedVideoDao().getAll() }
        screen.onNodeWithText("扫描本地文件").assertExists()
        screen.onNodeWithText("历史",useUnmergedTree = true).performClick()
        screen.onNodeWithText("导出恢复报告").assertExists()
        screen.activityRule.scenario.recreate()
        screen.onNodeWithText("导出恢复报告").assertExists()
        screen.onNodeWithText("概况").performClick()
        screen.waitForIdle()
        assertFalse(com.blitz.downloader.service.MediaRecoveryService.running.value)
        assertEquals(before,runBlocking { app.database.downloadedVideoDao().getAll() })
        val png = screen.onRoot().captureToImage().asAndroidBitmap()
        File(app.filesDir,"recovery-overview.png").outputStream().use { png.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        png.recycle()
        screen.runOnIdle {
            val vm = androidx.lifecycle.ViewModelProvider(screen.activity)[com.blitz.downloader.viewmodel.MediaRecoveryViewModel::class.java]
            vm.setGrant(android.net.Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADownload"))
        }
        screen.waitUntil(10000) {
            screen.onAllNodesWithText("请选择内部存储的 Download/bDouyin 文件夹").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(before,runBlocking { app.database.downloadedVideoDao().getAll() })
    }
}
