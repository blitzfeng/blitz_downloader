package com.blitz.downloader.activity

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.BlitzApp
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import com.blitz.downloader.data.db.RecoveryAuthor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class MediaRecoveryScreenTest {
    @get:Rule val screen = createAndroidComposeRule<MediaRecoveryActivity>()

    @Test fun unmatchedTabShowsAuthorCountAndCanReturnToOriginalOrder() {
        val app = screen.activity.application as com.blitz.downloader.RecoveryValidationApp
        val files = listOf("排序作者_一.mp4","排序作者_二.mp4","小作者_一.mp4").map { name ->
            File(app.fixture, "${com.blitz.downloader.model.RecoveryNames.root}/videos/$name")
        }
        try {
            for (file in files) { file.parentFile!!.mkdirs(); file.writeText("排序样例") }
            runBlocking { app.mediaRecovery.scan() }
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("未匹配"))
            screen.onNodeWithText("未匹配").performClick()
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("排序作者 · 未匹配视频 2 个"))
            screen.onNodeWithText("排序作者 · 未匹配视频 2 个").assertExists()
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("原顺序"))
            screen.onNodeWithText("原顺序").performClick()
            screen.onNodeWithText("原顺序").assertIsSelected()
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
        val chosen = RecoveryAuthor("新昵称$token", "第二个账号$token")
        val other = chosen.copy(secUserId = "第一个账号$token")
        val file = File(app.fixture, "${com.blitz.downloader.model.RecoveryNames.root}/videos/${oldName}_作品.mp4")
        file.parentFile!!.mkdirs()
        file.writeText("分组测试")
        fun open() {
            val tag = "link-author-$oldName"
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag))
            screen.onNodeWithTag(tag).performClick()
        }
        fun alias() = runBlocking { dao.authorAliases().first().find { it.fileAuthor == oldName } }
        try {
            runBlocking { dao.rememberAuthors(listOf(chosen, other)); app.mediaRecovery.scan() }
            screen.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("未匹配"))
            screen.onNodeWithText("未匹配").performClick()
            open()
            screen.onNodeWithText("关闭").performClick()
            assertNull(alias())
            open()
            screen.onNodeWithText("搜索昵称或作者 ID").performTextInput(chosen.nickname)
            screen.onNodeWithText(other.secUserId).assertExists()
            screen.onNodeWithText(chosen.secUserId).performClick()
            screen.waitUntil(10000) { alias()?.secUserId == chosen.secUserId }
            screen.onNodeWithText("已关联 · " + chosen.nickname).assertExists()
            open()
            screen.onNodeWithText("解除关联").performClick()
            screen.waitUntil(10000) { alias() == null }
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
