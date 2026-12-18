package com.blitz.downloader

import android.app.Application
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

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val databaseBackupCoordinator by lazy { com.blitz.downloader.data.DatabaseBackupCoordinator(this, appScope) }
    internal val preferenceRecovery by lazy { appScope.async { database.thresholdVideoDao().interrupt(); aiPreferenceRepository.recoverInterrupted() } }

    override fun onCreate() {
        super.onCreate()
        instance = this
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
