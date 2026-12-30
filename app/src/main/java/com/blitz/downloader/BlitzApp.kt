package com.blitz.downloader

import android.app.Application
import com.blitz.core.nas.NasTransport
import com.blitz.core.nas.NasUse
import com.blitz.core.nas.PersonalNas
import com.blitz.core.nas.NasLease
import com.blitz.downloader.cloud.Account
import com.blitz.downloader.cloud.BackupPolicy
import com.blitz.downloader.cloud.BackupTarget
import com.blitz.downloader.cloud.VideoIndex
import com.blitz.downloader.cloud.WebDav
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import com.blitz.downloader.data.AiPreferenceRepository
import com.blitz.downloader.data.AiTagSuggestionRepository
import com.blitz.downloader.data.DownloadedVideoRepository
import com.blitz.downloader.data.LikedListIndexRepository
import com.blitz.downloader.data.VideoTagRepository
import com.blitz.downloader.data.db.AppDatabase

open class BlitzApp : Application() {
    // 原有索引保管 VPS 的释放凭据。两套备份各自核对版本，共用管理页刷新信号。
    internal val videoIndex by lazy { VideoIndex(this, BackupTarget.VPS) }
    private val homeVideoIndex by lazy { VideoIndex(this, BackupTarget.HOME, videoIndex.revision) }
    internal fun videoIndexFor(target: BackupTarget) = when (target) {
        BackupTarget.VPS -> videoIndex
        BackupTarget.HOME -> homeVideoIndex
    }

    internal fun checkVideoHistory(force: Boolean = false, target: BackupTarget = BackupPolicy.selected(this)) {
        appScope.launch { videoIndexFor(target).history.check(force) }
    }

    val cameraVideoOrganizer by lazy { com.blitz.downloader.data.CameraVideoOrganizer(this) }

    open val aiPreferenceRepository by lazy { AiPreferenceRepository(this) }

    internal val tagThresholdRepository by lazy {
        com.blitz.downloader.data.TagThresholdRepository(this, database, videoTagRepository)
    }

    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }

    internal open suspend fun browseAuthorPosts(author: String, cursor: Long) =
        com.blitz.downloader.api.DouyinListApi.fetchUserPostPage(author, cursor)

    internal open val browseListService get() = com.blitz.downloader.api.DouyinApiClient.api

    open val mediaRecovery by lazy {
        val access = com.blitz.downloader.data.RecoveryMediaAccess(this)
        com.blitz.downloader.data.MediaRecoveryRepository(database, access,
            com.blitz.downloader.api.RecoveryDetailFetcher(),
            com.blitz.downloader.data.RecoveryBackupStore(this,database,access), databaseBackupCoordinator.maintenance)
    }

    val downloadedVideoRepository: DownloadedVideoRepository by lazy {
        DownloadedVideoRepository(this)
    }

    val videoTagRepository: VideoTagRepository by lazy {
        VideoTagRepository(this)
    }

    val likedListIndexRepository: LikedListIndexRepository by lazy { LikedListIndexRepository(database) { mediaRecovery.scope() } }

    /** 复用 AI repository；Gemini/Vertex 的 HTTP 客户端由 provider 内部共享。 */
    open val aiTagSuggestionRepository: AiTagSuggestionRepository by lazy {
        AiTagSuggestionRepository(this)
    }

    internal open fun cloudClient(account: Account, guard: () -> Unit) = WebDav(account,guard = guard)

    internal open suspend fun <T> withHomeClient(
        account: Account, wifiOnly: Boolean, guard: () -> Unit, block: suspend (WebDav) -> T
    ): T {
        suspend fun run(lease: NasLease) = block(WebDav(account, lease.client.newBuilder(), guard = {
            guard()
            lease.guard()
        }, registerPool = lease::register, home = true))
        val scope = account.personalId
        return if (scope == null) NasTransport.get(this).withLease(account.root(), NasUse.WEBDAV, wifiOnly, ::run)
        else PersonalNas.get(this).withBackup(scope, account.root(), wifiOnly, ::run)
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cloud by lazy { com.blitz.downloader.cloud.CloudStore(this) }

    internal fun onUserTagsChanged() {
        appScope.launch { cloud.onTagsChanged() }
    }

    val databaseBackupCoordinator by lazy { com.blitz.downloader.data.DatabaseBackupCoordinator(this, appScope) }
    internal val preferenceRecovery by lazy { appScope.async { database.thresholdVideoDao().interrupt(); aiPreferenceRepository.recoverInterrupted() } }

    override fun onCreate() {
        super.onCreate()
        instance = this
        cloud.migrateTagBackups()
        if (java.io.File(cloud.root,"restore-log").exists()) {
            runCatching { com.blitz.downloader.cloud.CloudRestore(this).recoverInterrupted() }
                .onFailure { cloud.prefs.edit().putBoolean("paused",true).putString("state","上次恢复待检查，请勿继续写入").commit() }
        }
        val home = java.io.File(noBackupFilesDir, com.blitz.downloader.cloud.BackupTarget.HOME.directory)
        val abandoned = listOf(cloud.root, home).flatMap { it.listFiles().orEmpty().asList() }.filter {
            it.isDirectory && (it.name.startsWith("preview-") || it.name.startsWith("restore-"))
        }
        appScope.launch {
            abandoned.forEach { it.deleteRecursively() }
        }
        preferenceRecovery
        appScope.launch {
            com.blitz.downloader.data.ThresholdVideoCleanup.watch(this@BlitzApp, database.tagThresholdDao())
        }
        registerActivityLifecycleCallbacks(databaseBackupCoordinator)
    }

    companion object {
        lateinit var instance: BlitzApp
            private set
    }
}
