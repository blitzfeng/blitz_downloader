package com.blitz.downloader.activity

import android.graphics.drawable.ColorDrawable
import android.widget.TextView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.recyclerview.widget.RecyclerView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.*
import com.blitz.downloader.R
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.data.db.TagEntity
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.sameInstance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TagFrequencySettingsTest {
    @get:Rule val screen = createAndroidComposeRule<TagManageActivity>()

    @Test
    fun rootsShowPersistedSwitchAndChildrenInherit() {
        val app = screen.activity.application as RecoveryValidationApp
        val dao = app.database.tagDao()
        val root = "顶层-${System.nanoTime()}"
        val child = "$root-子"
        val standalone = "$root-独立"
        val label = app.getString(R.string.tag_ai_frequency_label)
        val toggle = screen.onNodeWithText(label)
        val priority = screen.onNodeWithText(app.getString(R.string.tag_frequency_children_label))
        val ok = app.getString(android.R.string.ok)
        val cancel = app.getString(android.R.string.cancel)

        fun open(tag: String) {
            // 保存触发列表重绑，变化动画中的旧行也可能带有相同文本。
            val list = screen.activity.findViewById<RecyclerView>(R.id.rvTagManage)
            screen.waitUntil(5000) {
                screen.runOnUiThread { !list.hasPendingAdapterUpdates() && !list.isAnimating }
            }
            onView(allOf(
                withId(R.id.btnEditTagDescription),
                isDescendantOfA(sameInstance(list)),
                withParent(hasDescendant(allOf(withId(R.id.tvTagName), withText(tag)))),
            )).perform(click())
            val title = app.getString(R.string.tag_description_dialog_title, tag)
            screen.waitUntil(5000) { screen.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        }
        try {
            runBlocking { dao.insertAll(listOf(TagEntity(root, -3), TagEntity(child, -2, root), TagEntity(standalone, -1))) }
            screen.activityRule.scenario.recreate()
            screen.waitUntil(5000) {
                var firstTagLoaded = false
                screen.activityRule.scenario.onActivity { activity ->
                    firstTagLoaded = activity.findViewById<RecyclerView>(R.id.rvTagManage).findViewHolderForAdapterPosition(0)
                        ?.itemView?.findViewById<TextView>(R.id.tvTagName)?.text == root
                }
                firstTagLoaded
            }
            screen.activityRule.scenario.onActivity { activity ->
                activity.assertLightToolbarTheme()
                val list = activity.findViewById<RecyclerView>(R.id.rvTagManage)
                assertEquals(activity.getColor(R.color.color_surface), (list.background as ColorDrawable).color)
                val name = list.findViewById<TextView>(R.id.tvTagName)
                assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(
                    name.currentTextColor, activity.getColor(R.color.color_surface),
                ) >= 4.5)
            }
            open(root)
            toggle.assertIsOn().performClick()
            priority.assertIsOff().performClick()
            screen.onNodeWithText(cancel).performClick()
            open(root)
            toggle.assertIsOn().performClick()
            priority.assertIsOff().performClick()
            screen.onNodeWithText(ok).performClick()
            screen.waitUntil(5000) { runBlocking { dao.getAllEntities().first { it.tagName == root }.aiFrequencyEnabled == false } }
            open(root)
            toggle.assertIsOff()
            priority.assertIsOn()
            screen.onNodeWithText(cancel).performClick()
            open(child)
            toggle.assertDoesNotExist()
            priority.assertDoesNotExist()
            screen.onNodeWithText(cancel).performClick()
            open(standalone)
            toggle.assertIsOn()
            priority.assertDoesNotExist()
            screen.onNodeWithText(cancel).performClick()
        } finally {
            runBlocking { listOf(child, root, standalone).forEach { dao.delete(it) } }
        }
    }
}
