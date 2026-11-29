package com.blitz.downloader.activity

import android.content.Intent
import android.graphics.Rect
import android.view.View
import android.widget.CheckBox
import android.widget.RadioButton
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.*
import kotlinx.coroutines.runBlocking
import com.blitz.downloader.data.db.*
import com.blitz.downloader.R
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.model.RecoveryNames
import com.blitz.downloader.api.Author
import com.blitz.downloader.api.AwemeItem
import com.blitz.downloader.api.Video
import com.blitz.downloader.viewmodel.ShellNavViewModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class ListRecoveryControlsTest {
    companion object {
        @JvmStatic @org.junit.BeforeClass fun grantFixtureMediaAccess() {
            val instrument = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            val pkg = instrument.targetContext.packageName
            check(pkg == "com.blitz.downloader.recoveryvalidation")
            com.blitz.downloader.util.MediaPermissions.requiredPermissions().forEach {
                instrument.uiAutomation.grantRuntimePermission(pkg, it)
            }
        }
    }
    @get:Rule val screen = createAndroidComposeRule<MainActivity>()

    @Test fun floatingActionSubmitsFromBottomAndCanBeHidden() {
        val app = screen.activity.application as RecoveryValidationApp
        val button = "后台匹配已加载页（1 页）"
        val preference = "显示后台匹配浮窗"
        val author = Author(secUid = "float-fixture", nickname = "浮窗作者", avatarThumb = null)
        val video = Video(playAddr = null, cover = null, dynamicCover = null, duration = 3000, ratio = null)
        app.fixturePosts = (1..54).map { n ->
            AwemeItem(awemeId = (7330000000000000000L + n).toString(), desc = "浮窗作品$n", createTime = 1,
                author = author, video = video, statistics = null, shareUrl = null)
        }
        fun openSettings() = screen.runOnIdle {
            screen.activity.startActivity(Intent(screen.activity, MediaRecoveryActivity::class.java))
        }
        try {
            File(app.fixture, RecoveryNames.root).mkdirs()
            screen.runOnIdle {
                ViewModelProvider(screen.activity)[ShellNavViewModel::class.java].requestAuthorPosts(
                    author.secUid, author.nickname, MainActivity.TAB_MANAGE, MainActivity.TAB_DOWNLOAD)
            }
            screen.waitUntil(10000) { screen.onAllNodesWithText(button).fetchSemanticsNodes().isNotEmpty() }
            openSettings()
            screen.onNodeWithText(preference).assertIsOn().performClick()
            screen.onNodeWithText("返回").performClick()
            screen.onNodeWithText(button).assertDoesNotExist()
            openSettings()
            screen.onNodeWithText(preference).assertIsOff().performClick()
            screen.onNodeWithText("返回").performClick()
            screen.onNodeWithText(button).assertIsDisplayed()
            val scroll = screen.activity.findViewById<NestedScrollView>(R.id.nestedScrollView)
            screen.runOnIdle { scroll.scrollTo(0, scroll.getChildAt(0).height) }
            val before = screen.runOnIdle {
                assertTrue("已滚出首屏", scroll.scrollY > scroll.height)
                val floating = Rect()
                val bar = Rect()
                assertTrue(screen.activity.findViewById<View>(R.id.recoveryFloatingAction).getGlobalVisibleRect(floating))
                assertTrue(screen.activity.findViewById<View>(R.id.bottomBar).getGlobalVisibleRect(bar))
                assertTrue(floating.bottom <= bar.top)
                scroll.scrollY
            }
            screen.onNodeWithText(button).assertIsDisplayed().performTouchInput { click() }
            val done = "第 1 页匹配完成"
            screen.waitUntil(20000) { screen.onAllNodesWithText(done).fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithText(done).performTouchInput { click() }
            screen.onNodeWithText("共 54 条", substring = true).assertIsDisplayed()
            screen.onNodeWithText("关闭").performClick()
            screen.runOnIdle { assertEquals(before, scroll.scrollY) }
        } finally {
            app.fixturePosts = emptyList()
            app.getSharedPreferences("media_recovery", 0).edit().remove("show_list_match_float").apply()
        }
    }

    @Test fun legacyIndexHintOpensPostsWithoutLoadingTheLikedList() {
        val app = screen.activity.application as RecoveryValidationApp
        val id = (System.currentTimeMillis() * 1000L).toString()
        val owner = "index-ui-$id"
        val source = com.blitz.downloader.data.likedListIndexSourceKey(owner)
        val file = File(app.fixture, "${RecoveryNames.root}/videos/线索作者_旧作品.mp4")
        file.parentFile!!.mkdirs()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets.open("video-tap.mp4")
            .use { input -> file.outputStream().use(input::copyTo) }
        try {
            runBlocking {
                val row = LikedListIndexItemEntity(source,id,0,"旧作品","线索作者","test-author","旧作品",10,false,0,1,0,0)
                app.database.likedListIndexDao().checkpointPage(
                    LikedListIndexSessionEntity(source,"like",owner,state="running",maxItems=100,nextSourcePosition=1),
                    listOf(row))
                app.mediaRecovery.scan()
            }
            screen.waitUntil(10000) { screen.activity.findViewById<CheckBox>(R.id.cbRecovery) != null }
            screen.runOnIdle {
                screen.activity.findViewById<android.widget.EditText>(R.id.etUrlInput)
                    .setText("https://www.douyin.com/user/$owner")
                screen.activity.findViewById<android.view.View>(R.id.btnOpenLikeIndex).performClick()
            }
            screen.onNodeWithText("匹配已索引作品").performClick()
            val hint = "线索作者（1 条） · 查看 Posts"
            screen.waitUntil(12000) { screen.onAllNodesWithText(hint).fetchSemanticsNodes().isNotEmpty() }
            screen.onNodeWithText("匹配已索引作品").performClick()
            screen.waitUntil(10000) {
                screen.onAllNodesWithText("当前索引没有待匹配的作品").fetchSemanticsNodes().isNotEmpty()
            }
            val requests = app.requests.get()
            screen.onNodeWithText("从头匹配已索引作品").performScrollTo().performClick()
            screen.waitUntil(12000) {
                screen.onAllNodesWithText("本次已匹配 1 / 1 条", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(requests, app.requests.get())
            screen.onNodeWithText(hint).performScrollTo().performClick()
            screen.waitUntil(10000) {
                screen.activity.findViewById<RadioButton>(R.id.rbKindPost).isChecked &&
                    screen.activity.findViewById<android.widget.EditText>(R.id.etUrlInput).text.contains("test-author")
            }
            screen.waitUntil(10000) {
                screen.onAllNodesWithText("后台匹配已加载页（1 页）").fetchSemanticsNodes().isNotEmpty()
            }
        } finally { file.delete() }
    }

    @Test fun checkboxAndPreparedIndexSurviveRecreation() {
        val app = screen.activity.application as RecoveryValidationApp
        File(app.fixture, RecoveryNames.root).mkdirs()
        screen.waitUntil(10000) { screen.activity.findViewById<CheckBox>(R.id.cbRecovery) != null }
        screen.runOnIdle {
            val box = screen.activity.findViewById<CheckBox>(R.id.cbRecovery)
            assertFalse(box.isChecked)
            box.performClick()
            screen.activity.findViewById<RadioButton>(R.id.rbKindCollection).performClick()
        }
        fun awaitReady() = screen.waitUntil(15000) {
            screen.onAllNodesWithText("暂无已加载的作品页", substring = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        awaitReady()
        screen.activityRule.scenario.recreate()
        awaitReady()
        screen.runOnIdle {
            val box = screen.activity.findViewById<CheckBox>(R.id.cbRecovery)
            assertTrue(box.isChecked)
            assertFalse(screen.activity.findViewById<android.view.View>(R.id.fabParse).isEnabled)
            assertTrue(screen.activity.findViewById<RadioButton>(R.id.rbKindCollection).isChecked)
            box.performClick()
        }
        screen.waitUntil(5000) { screen.onAllNodesWithText("失联记录").fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() }
    }
}
