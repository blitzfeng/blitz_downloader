package com.blitz.downloader.probe

import com.blitz.downloader.data.OpenAiFiles
import com.blitz.downloader.llm.providers.ThresholdVideoProtocol
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProbeLifecycleTest {
    private val clip = File("src/nasProbe/res/raw/probe_motion.mp4")
    private val calls = CopyOnWriteArrayList<String>()
    private val cleanup = CopyOnWriteArrayList<String>()

    // 保留正式文件接口的 multipart、过期参数和删除响应校验。拦截器不发起网络请求。
    private fun files(
        upload: Int = 200, delete: Int = 200,
        onUpload: () -> Unit = {}, onDelete: () -> Unit = {}
    ): OpenAiFiles = OpenAiFiles(OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        assertEquals("Bearer dummy", req.header("Authorization"))
        assertEquals("api.openai.com", req.url.host)
        val call = "${req.method} ${req.url.encodedPath}"
        calls.add(call)
        val code = when (call) {
            "POST /v1/files" -> {
                val parts = (req.body as MultipartBody).parts.associate {
                    it.headers!!["Content-Disposition"]!! to Buffer().apply { it.body.writeTo(this) }.readByteArray()
                }
                assertEquals("3600", parts.getValue("form-data; name=\"expires_after[seconds]\"").decodeToString())
                assertEquals("created_at", parts.getValue("form-data; name=\"expires_after[anchor]\"").decodeToString())
                assertArrayEquals(clip.readBytes(), parts.getValue("form-data; name=\"file\"; filename=\"comparison.mp4\""))
                onUpload()
                upload
            }
            "DELETE /v1/files/file-local" -> {
                onDelete()
                delete
            }
            else -> error("意外请求")
        }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("local")
            .body("""{"id":"file-local","deleted":true}""".toResponseBody()).build()
    }.build())

    private suspend fun video(api: OpenAiFiles, analyze: suspend (String) -> Unit) {
        withProbeVideo(clip, "dummy", api, cleanup::add, analyze)
    }

    private fun assertDeleted() {
        assertEquals(listOf("POST /v1/files", "DELETE /v1/files/file-local"), calls)
        assertEquals(listOf("临时文件已清理"), cleanup)
    }

    @Test fun invalidVideoEvidenceStillDeletesUploadedFile() = runBlocking {
        val error = runCatching {
            video(files()) { id ->
                val refs = mapOf(ThresholdVideoProtocol.UPPER to id)
                ThresholdVideoProtocol.parse(JsonParser.parseString("""{"status":"completed","output":[]}""").asJsonObject,
                    refs, mapOf(ThresholdVideoProtocol.UPPER to 2000L))
            }
        }.exceptionOrNull()
        assertEquals("缺少可核对的动态画面", error?.message)
        assertDeleted()
    }

    @Test fun failedUploadDoesNotAnalyzeOrDelete() = runBlocking {
        val error = runCatching { video(files(upload = 403)) { fail() } }.exceptionOrNull()
        assertTrue(aiError(requireNotNull(error)).contains("403"))
        assertEquals(listOf("POST /v1/files"), calls)
        assertTrue(cleanup.isEmpty())
    }

    @Test fun unconfirmedDeletionPreventsSuccess() = runBlocking {
        val error = runCatching { video(files(delete = 503)) {} }.exceptionOrNull()
        assertTrue(aiError(requireNotNull(error)).contains("删除未确认"))
        assertEquals("临时文件删除未确认，已请求一小时过期", cleanup.single())
    }

    @Test fun failedDeleteDoesNotMaskModelFailureOrStopRead() = runBlocking {
        val reported = CompletableDeferred<String>()
        val meter = ReadMeter(0, 32, 1000)
        withTimeout(5000) {
            runProbeChecks(Mode.BOTH,
                ai = { video(files(delete = 500)) { throw IOException("HTTP 429 dummy file-local") } },
                nas = { ready ->
                    ready()
                    assertEquals("HTTP 429，检查额度或请求频率", reported.await())
                    pumpReads(1, 32, 16, meter, { 1L }, { it.length }, { _, _ -> false }, {}, { fail() })
                },
                aiStatus = { reported.complete(it) }, nasFailed = { throw it })
        }
        assertEquals(32L, meter.bytes)
        assertEquals("临时文件删除未确认，已请求一小时过期", cleanup.single())
    }

    @Test fun cancelDuringUploadCleansReturnedIdWithoutStartingModel() = runBlocking {
        val work = launch {
            val job = currentCoroutineContext().job
            video(files(onUpload = { job.cancel() })) { fail() }
        }
        work.join()
        assertTrue(work.isCancelled)
        assertDeleted()
    }

    @Test fun cancelDuringModelWaitsForCleanupBeforeRestart() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val deleting = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val status = CopyOnWriteArrayList<String>()
        val retry = CompletableDeferred<Unit>()
        withTimeout(8000) {
            val job = launch {
                runProbeChecks(Mode.BOTH, ai = {
                    video(files(delete = 500, onDelete = {
                        deleting.complete(Unit)
                        assertTrue(release.await(5,TimeUnit.SECONDS))
                    })) {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }, nas = { ready -> ready(); awaitCancellation() }, aiStatus = status::add, nasFailed = { throw it })
            }
            started.await()
            job.cancel()
            deleting.await()
            val next = launch(start = CoroutineStart.UNDISPATCHED) {
                runProbeChecks(Mode.NAS, ai = { fail() }, nas = { retry.complete(Unit) },
                    aiStatus = { fail() }, nasFailed = { throw it })
            }
            try {
                assertFalse(retry.isCompleted)
            } finally {
                release.countDown()
            }
            joinAll(job, next)
            assertTrue(job.isCancelled && retry.isCompleted)
        }
        assertEquals(listOf("已取消"), status)
        assertEquals("临时文件删除未确认，已请求一小时过期", cleanup.single())
        assertEquals(listOf("POST /v1/files", "DELETE /v1/files/file-local"), calls)
    }

    @Test fun nasFailureAfterReadyAllowsModelAndCleanupToFinish() = runBlocking {
        val analyzing = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        withTimeout(5000) {
            runProbeChecks(Mode.BOTH, ai = {
                video(files()) {
                    analyzing.complete(Unit)
                    disconnected.await()
                }
            }, nas = { ready ->
                ready()
                analyzing.await()
                throw ProbeFailure("家庭直连已中断")
            }, aiStatus = { fail() }, nasFailed = {
                assertEquals("家庭直连已中断", safeError(it))
                disconnected.complete(Unit)
            })
        }
        assertDeleted()
    }

    @Test fun preflightFailureSkipsUploadAndIndependentAiStillWorks() = runBlocking {
        val status = mutableListOf<String>()
        val ai: suspend () -> Unit = { video(files()) {} }
        runProbeChecks(Mode.BOTH, ai, nas = { throw IOException("private") },
            aiStatus = status::add, nasFailed = { assertFalse(safeError(it).contains("private")) })
        assertTrue(calls.isEmpty())
        assertEquals("NAS 预检未通过，未发起 AI 请求", status.single())
        runProbeChecks(Mode.AI, ai, nas = { fail() }, aiStatus = { fail() }, nasFailed = { throw it })
        assertDeleted()
    }
}
