package com.blitz.downloader.activity

import android.app.ActivityManager
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.lifecycle.Lifecycle
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.RecoveryValidationApp
import com.blitz.downloader.config.AiConnectionConfig
import com.blitz.downloader.config.AiService
import com.blitz.downloader.data.VideoTagRepository
import com.blitz.downloader.data.db.AiPreferenceRunEntity
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.llm.providers.OpenAiProvider
import com.blitz.downloader.llm.providers.OpenAiResponsesApi
import com.blitz.downloader.model.PreferenceRule
import com.blitz.downloader.service.PreferenceLearningService
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import okhttp3.OkHttpClient
import okio.buffer
import okio.sink
import okio.source
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

@RunWith(AndroidJUnit4::class)
class PreferenceLearningBackgroundTest {
    @Test fun inFlightHttpRequestFinishesAfterHome() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as? RecoveryValidationApp
        assumeTrue("只在隔离验证包中启动 HTTP 测试", app != null)
        requireNotNull(app)
        app.preferenceRecovery.await()
        val repository = app.aiPreferenceRepository
        val tags = VideoTagRepository(app, repository.db)
        val caseId = UUID.randomUUID().toString()
        repository.db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = caseId, downloadType = "post", userName = "测试"))
        val tagName = "后台网络测试"
        repository.db.tagDao().insert(TagEntity(tagName))
        tags.addTagsAsUserEdit(listOf(caseId), listOf(tagName))
        val tagId = repository.db.tagDao().getAllEntities().single { it.tagName == tagName }.id
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 30_000
            val api = Retrofit.Builder().baseUrl("http://127.0.0.1:${server.localPort}/")
                .client(OkHttpClient()).addConverterFactory(GsonConverterFactory.create()).build()
                .create(OpenAiResponsesApi::class.java)
            app.fixturePreferenceProvider = OpenAiProvider(AiConnectionConfig(AiService.OPENAI, "fixture"), api)
            val plan = repository.createPlan()
            val node = repository.dao.nodes(plan.id).single()
            val rule = PreferenceRule("tag", listOf(tagId), "只使用合成资料", emptyList(), emptyList(),
                emptyList(), emptyList(), listOf(node.nodeId), emptyList(), insufficientEvidence = true)
            val gson = Gson()
            val output = gson.toJson(mapOf("rules" to listOf(rule)))
            val response = gson.toJson(mapOf("status" to "completed", "output" to listOf(
                mapOf("type" to "message", "content" to listOf(mapOf("type" to "output_text", "text" to output))),
            )))
            val received = CompletableDeferred<Unit>()
            val respond = CompletableDeferred<Unit>()
            val backend = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                server.accept().use { socket ->
                    socket.soTimeout = 8_000
                    val input = socket.source().buffer()
                    assertTrue(input.readUtf8LineStrict().startsWith("POST /v1/responses "))
                    var length = 0L
                    while (true) {
                        val header = input.readUtf8LineStrict()
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toLong()
                    }
                    assertTrue(input.readUtf8(length).contains(caseId))
                    received.complete(Unit)
                    respond.await()
                    socket.sink().buffer().use { reply ->
                        reply.writeUtf8("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n")
                        reply.writeUtf8("Content-Length: ${response.toByteArray().size}\r\nConnection: close\r\n\r\n")
                        reply.writeUtf8(response)
                    }
                }
            }
            try {
                ActivityScenario.launch<PreferenceLearningActivity>(PreferenceLearningActivity.intent(app)).use { scenario ->
                    backend.start()
                    scenario.onActivity { activity -> assertTrue(PreferenceLearningService.start(activity, plan.id, false)) }
                    withTimeout(20_000) { received.await() }
                    shell("input keyevent KEYCODE_HOME")
                    withTimeout(8_000) { while (scenario.state == Lifecycle.State.RESUMED) delay(50) }
                    assertEquals("RUNNING", repository.dao.run(plan.id)?.status)
                    respond.complete(Unit)
                    withTimeout(8_000) {
                        while (repository.dao.run(plan.id)?.status in setOf("RUNNING", "MERGING")) delay(50)
                    }
                    assertFalse(scenario.state == Lifecycle.State.RESUMED)
                    val run = repository.dao.run(plan.id)
                    assertEquals(run?.lastError, "READY_FOR_REVIEW", run?.status)
                    assertEquals("SUCCEEDED", repository.dao.nodes(plan.id).single().status)
                }
            } finally {
                PreferenceLearningService.cancelLearning()
                app.fixturePreferenceProvider = null
                server.close()
                backend.cancel()
            }
        }
    }

    @Test fun foregroundServiceFinishesLocalValidationAfterHome() = runBlocking {
        checkLocalValidation(screenOff = false)
    }

    @Test fun foregroundServiceFinishesLocalValidationWhileDisplayIsOff() = runBlocking {
        // 真机测试套件默认不熄灭用户的屏幕。
        assumeTrue(InstrumentationRegistry.getArguments().getString("testScreenOff") == "true")
        checkLocalValidation(screenOff = true)
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
    ).bufferedReader().use { it.readText() }

    private suspend fun checkLocalValidation(screenOff: Boolean): Unit = kotlinx.coroutines.coroutineScope {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BlitzApp
        val db = app.aiPreferenceRepository.db
        app.preferenceRecovery.await()
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val dao = db.aiPreferenceDao()
        val power = app.getSystemService(PowerManager::class.java)
        val wakeLockTag = "${app.packageName}:${PreferenceLearningService.WAKE_LOCK_TAG}"
        fun wakeLockHeld() = shell("dumpsys power").lineSequence().any {
            it.contains("PARTIAL_WAKE_LOCK") && it.contains(wakeLockTag)
        }
        // 空清单只会触发本地过期判断，测试始终不会发出模型请求。
        dao.saveRun(AiPreferenceRunEntity(id, "PLANNED", "{}", 1, "[]", 0, 0, 0, null, now, now))
        val locked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val transaction = launch(Dispatchers.IO) {
            db.withTransaction {
                locked.complete(Unit)
                release.await()
            }
        }
        try {
            withTimeout(5_000) { locked.await() }
            ActivityScenario.launch<PreferenceLearningActivity>(PreferenceLearningActivity.intent(app)).use { scenario ->
                scenario.onActivity { activity -> assertTrue(PreferenceLearningService.start(activity, id, false)) }
                val manager = app.getSystemService(ActivityManager::class.java)
                @Suppress("DEPRECATION")
                suspend fun waitForForegroundService() = withTimeout(8_000) {
                    while (manager.getRunningServices(100).none {
                        it.service.className == PreferenceLearningService::class.java.name && it.foreground
                    }) delay(50)
                }
                waitForForegroundService()
                shell("input keyevent KEYCODE_HOME")
                withTimeout(8_000) {
                    while (scenario.state == Lifecycle.State.RESUMED) delay(50)
                }
                waitForForegroundService()
                if (screenOff) {
                    shell("input keyevent KEYCODE_SLEEP")
                    withTimeout(8_000) { while (power.isInteractive) delay(50) }
                    assertTrue("息屏后，学习服务应保持 CPU 唤醒锁", wakeLockHeld())
                }
                release.complete(Unit)
                withTimeout(8_000) {
                    while (dao.run(id)?.status != "STALE") delay(50)
                }
                if (screenOff) {
                    assertFalse("任务落库时屏幕应保持关闭", power.isInteractive)
                    withTimeout(8_000) { while (wakeLockHeld()) delay(50) }
                }
            }
        } finally {
            if (screenOff) shell("input keyevent KEYCODE_WAKEUP")
            release.complete(Unit)
            transaction.join()
            db.withTransaction {
                db.openHelper.writableDatabase.execSQL(
                    "DELETE FROM ai_preference_learning_run WHERE runId = ?", arrayOf(id),
                )
            }
        }
    }
}
