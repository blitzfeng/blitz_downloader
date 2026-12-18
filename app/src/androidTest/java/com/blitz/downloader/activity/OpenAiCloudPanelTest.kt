package com.blitz.downloader.activity

import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.data.*
import com.blitz.downloader.dialog.OpenAiAssetsRow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class OpenAiCloudPanelTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun reviewBeforeUploadingAndRetryOnlyMissing() {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".recoveryvalidation"))
        val a = OpenAiMedia.jpeg(byteArrayOf(1))
        val b = OpenAiMedia.jpeg(byteArrayOf(2))
        val snapshot = AssetSnapshot("fixture",mapOf("通用规则" to "2", "图片 · 上" to "2"),
            mapOf("上" to a, "下" to b), mapOf("source" to listOf("动作 · 刚达标","舞蹈 · 略低")))
        val ledger = FileLedger(owner = "fixture",baseline = mapOf("通用规则" to "1","图片 · 上" to "1"))
        val main = ManagedFile("fixture","video",FileUse.THRESHOLD,RemoteFile("file-main",null),sourceIds=setOf("source"))
        ledger.files += main
        val sent = mutableListOf<Int>()
        val fake = object : CloudActions {
            override suspend fun panel(acknowledge: Boolean, remove: String?, disable: Boolean, cleanup: Boolean): AssetPanel {
                if (disable) { ledger.enabled = false; ledger.files.clear() }
                if (acknowledge) ledger.baseline = snapshot.versions
                return AssetPanel(snapshot,ledger,true)
            }
            override suspend fun removeVideo(file: ManagedFile) {
                assertEquals(main,file)
                check(ledger.files.remove(file))
            }
            override suspend fun sync(panel: AssetPanel) {
                sent.add(panel.needed.size)
                ledger.enabled = true
                ledger.files += ManagedFile("fixture",panel.needed.first().hash,FileUse.REFERENCE,
                    RemoteFile("file-test",null))
                if (sent.size == 1) ledger.errors[b.hash] = "HTTP 503" else ledger.errors.clear()
            }
        }
        fun wait(text: String) = compose.waitUntil(10000) {
            compose.onAllNodesWithText(text,substring=true).fetchSemanticsNodes().isNotEmpty()
        }
        fun click(label: String) {
            wait(label)
            compose.onNodeWithText(label).performClick()
        }
        ActivityScenario.launch(TagThresholdActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { OpenAiAssetsRow(fake) } }
            click("OpenAI 云端资料管理")
            wait("有 2 项变更")
            click("稍后处理")
            assertEquals(0,sent.size)
            click("OpenAI 云端资料管理")
            wait("动作 · 刚达标、舞蹈 · 略低")
            click("移除云端视频")
            click("取消")
            assertEquals(listOf(main),ledger.files)
            click("移除云端视频")
            click("确认")
            wait("样例视频 · 0 个")
            assertEquals(0,sent.size)
            click("标为已读")
            wait("已查看最新资料")
            click("同步待处理参考图")
            click("取消")
            assertEquals(0,sent.size)
            click("同步待处理参考图")
            click("确认")
            wait("HTTP 503")
            wait("已上传 · 长期保存")
            click("同步待处理参考图")
            click("确认")
            compose.waitForIdle()
            assertEquals(listOf(2,1),sent)
            click("关闭复用并清理")
            click("确认")
            wait("参考图复用已关闭")
        }
    }
}
