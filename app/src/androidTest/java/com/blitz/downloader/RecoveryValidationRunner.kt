package com.blitz.downloader

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.runner.AndroidJUnitRunner
import com.blitz.downloader.api.RecoveryDetailFetcher
import com.blitz.downloader.data.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.util.UUID

/** 仅独立验证变体选择该 runner，页面和前台服务共用合成存储与模拟请求。 */
class RecoveryValidationRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application {
        check(context.packageName == "com.blitz.downloader.recoveryvalidation")
        return super.newApplication(javaClass.classLoader,RecoveryValidationApp::class.java.name,context)
    }
}

class RecoveryValidationApp : BlitzApp() {
    @Volatile internal var homeFixture: Interceptor? = null
    internal override suspend fun <T> withHomeClient(
        account: com.blitz.downloader.cloud.Account, wifiOnly: Boolean, guard: () -> Unit,
        block: suspend (com.blitz.downloader.cloud.WebDav) -> T
    ): T {
        require(account.root().host == "home.example.invalid")
        val client = OkHttpClient.Builder().addInterceptor(checkNotNull(homeFixture))
        return block(com.blitz.downloader.cloud.WebDav(account, client, guard = guard, home = true))
    }

    @Volatile internal var cloudFixture: Interceptor? = null
    internal override fun cloudClient(account: com.blitz.downloader.cloud.Account, guard: () -> Unit): com.blitz.downloader.cloud.WebDav {
        require(account.root().host == "example.invalid")
        return com.blitz.downloader.cloud.WebDav(account,OkHttpClient.Builder().addInterceptor(checkNotNull(cloudFixture)),guard)
    }

    @Volatile var fixturePreferenceProvider: com.blitz.downloader.llm.LlmProvider? = null
    override val aiPreferenceRepository by lazy {
        val db = Room.inMemoryDatabaseBuilder(this, com.blitz.downloader.data.db.AppDatabase::class.java).build()
        AiPreferenceRepository(this, db) { listOfNotNull(fixturePreferenceProvider) }
    }

    var fixtureAiProvider: com.blitz.downloader.llm.LlmProvider? = null
    override val aiTagSuggestionRepository by lazy {
        AiTagSuggestionRepository(this) { checkNotNull(fixtureAiProvider) { "验证包只使用合成 AI 响应" } }
    }

    var fixturePosts: List<com.blitz.downloader.api.AwemeItem> = emptyList()
    @Volatile var lastPostsAuthor: String? = null
    override suspend fun browseAuthorPosts(author: String, cursor: Long): Result<com.blitz.downloader.api.DouyinListPage> {
        lastPostsAuthor = author
        return Result.success(com.blitz.downloader.api.DouyinListPage(fixturePosts, false, 0, 0))
    }

    var listTransport: com.blitz.downloader.api.DouyinApiService? = null
    override val browseListService get() = checkNotNull(listTransport) { "验证包需要提供合成列表响应" }
    @Volatile var recoveryTestSession = "sessionid=simulated-only"
    @Volatile var detailStatus = 200
    val requests = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var waitForQuery: java.util.concurrent.CountDownLatch? = null
    val fixture by lazy { File(cacheDir,"ui-" + UUID.randomUUID()).also { it.mkdirs() } }
    override val mediaRecovery by lazy {
        fixtureRepository(database, RecoveryMediaAccess(this,fixture))
    }

    fun fixtureRepository(db: com.blitz.downloader.data.db.AppDatabase, access: RecoveryMediaAccess): MediaRecoveryRepository {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            waitForQuery?.await(10, java.util.concurrent.TimeUnit.SECONDS)
            val id = chain.request().url.queryParameter("aweme_id")!!
            val body = """{"status_code":0,"aweme_detail":{"aweme_id":"$id","create_time":1234567890,"desc":"合成画面","user_digged":1,"collect_stat":1,"author":{"nickname":"测试作者","sec_uid":"test"},"video":{"duration":3000}}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(detailStatus).message("fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return MediaRecoveryRepository(db,access,RecoveryDetailFetcher(client),RecoveryBackupStore(this,db,access),
            databaseBackupCoordinator.maintenance,cookie = { recoveryTestSession })
    }
}
