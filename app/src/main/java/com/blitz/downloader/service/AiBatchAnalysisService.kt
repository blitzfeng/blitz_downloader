package com.blitz.downloader.service

import android.app.NotificationChannel
import android.app.NotificationManager
import com.blitz.downloader.data.BatchReviewSelection
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import com.blitz.downloader.data.DownloadedMediaReadResolver
import android.os.IBinder
import android.util.Log
import androidx.room.withTransaction
import com.blitz.downloader.data.db.BatchAnalysisItemEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.R
import com.blitz.downloader.activity.BatchTagReviewActivity
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.AiTagSuggestionPendingEntity
import com.blitz.downloader.util.VideoFrameExtractor
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 前台批量 AI 标签分析服务：
 *
 * 参照 [com.blitz.downloader.download.DownloadService] 架构：
 * 前台通知、批次内最多三条并发分析、进度更新、完成后停止。
 *
 * 有界并发调用 [com.blitz.downloader.data.AiTagSuggestionRepository.requestSuggestion] 获取建议，
 * 成功项把返回的 analysisId 与建议标签名 upsert 进 `ai_tag_suggestion_pending` 表；
 * 失败项记录日志并跳过继续处理下一条，不中断队列。
 */
class AiBatchAnalysisService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val working = AtomicBoolean(false)
    @Volatile private var selectionKey: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        selectionKey = intent?.getStringExtra(BatchReviewSelection.EXTRA)
        ensureChannel()
        startForegroundInitial()
        ensureWorker()
        return START_NOT_STICKY
    }

    private fun startForegroundInitial() {
        val notif = buildProgressNotification(done = 0, total = 0, indeterminate = true)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, FOREGROUND_ID, notif, type)
    }

    private fun ensureWorker() {
        if (!working.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (true) {
                    val job = pendingJobs.poll() ?: break
                    try {
                        processJob(job)
                    } catch (e: Exception) {
                        Log.e(TAG, "batch analysis job failed", e)
                        withContext(NonCancellable + Dispatchers.IO) {
                            val dao = BlitzApp.instance.database.batchAnalysisDao()
                            dao.failUnfinished(job.sessionId, "分析中断，请重新分析或人工打标签")
                            dao.finish(job.sessionId)
                        }
                        AiBatchAnalysisEvents.setAnalyzing(false)
                        if (e is CancellationException) throw e
                    } finally {
                        com.blitz.downloader.data.ThresholdReviewQueue.close(job.sessionId)
                        activeSessionIds.remove(job.sessionId)
                        AiWorkGate.release(batchOwner(job.sessionId))
                    }
                }
            } finally {
                working.set(false)
                if (pendingJobs.isEmpty()) {
                    stopForegroundCompat()
                    stopSelf()
                } else {
                    ensureWorker()
                }
            }
        }
    }

    private suspend fun processJob(job: BatchAnalysisJob) {
        val awemeIds = job.awemeIds.distinct()
        val total = awemeIds.size
        if (total == 0) return

        AiBatchAnalysisEvents.setAnalyzing(true, total)
        updateProgress(done = 0, total = total, indeterminate = false)

        val app = BlitzApp.instance
        com.blitz.downloader.llm.AiAnalysisLogStore.clear()
        val media = DownloadedMediaReadResolver(this)
        val videoRepo = app.downloadedVideoRepository
        val tagRepo = app.videoTagRepository
        val aiRepo = app.aiTagSuggestionRepository
        val pendingDao = app.database.aiTagSuggestionPendingDao()
        val sessionDao = app.database.batchAnalysisDao()

        // 确保所有标签均已分配稳定唯一数值 ID
        withContext(Dispatchers.IO) {
            app.database.withTransaction { tagRepo.backfillTagIds() }
        }

        com.blitz.downloader.data.ThresholdReviewQueue.start(this,job.sessionId)
        val summary = AiBatchAnalysisCoordinator().run(awemeIds, analyze = { awemeId ->
            var failureReason = "分析失败，请人工打标签或重新分析"
            val success = withContext(Dispatchers.IO) {
                sessionDao.setResult(job.sessionId, awemeId, BatchAnalysisItemEntity.RUNNING)
                try {
                    val video = videoRepo.getByAwemeIds(listOf(awemeId)).firstOrNull()
                    if (video == null) {
                        failureReason = "视频记录不存在"
                        Log.w(TAG, "Video not found for $awemeId")
                        return@withContext false
                    }

                    val videoUri = media.uriFor(video.filePath)
                    val coverBytes = VideoFrameExtractor.analysisCover(this@AiBatchAnalysisService,
                        media.uriFor(video.coverPath), videoUri)
                    if (coverBytes == null) {
                        failureReason = "无法读取视频或封面，请检查本地文件及目录授权"
                        return@withContext false
                    }

                    val outcome = aiRepo.requestSuggestion(
                        awemeId = video.awemeId,
                        secUserId = video.videoAuthorSecUserId,
                        desc = video.desc,
                        coverBytes = coverBytes,
                        videoUri = videoUri,
                        authorName = video.userName, batchId = job.sessionId,
                    )

                    outcome.fold(
                        onSuccess = { result ->
                            val candidateNames = if (result.candidateTagNames.isNotEmpty()) {
                                result.candidateTagNames.distinct()
                            } else {
                                val allTags = tagRepo.getAvailableTagEntities()
                                val tagMap = allTags.associate { it.id to it.tagName }
                                result.candidateTagIds.mapNotNull { tagMap[it] }.distinct()
                            }
                            val suggestedTags = candidateNames.joinToString("|")
                            Log.i(TAG, "[$awemeId] 建议标签: $suggestedTags")

                            app.database.withTransaction {
                                pendingDao.upsert(
                                    AiTagSuggestionPendingEntity(
                                        awemeId = video.awemeId,
                                        analysisId = result.analysisId,
                                        suggestedTags = suggestedTags,
                                        generatedAtMillis = System.currentTimeMillis(),
                                    ),
                                )
                                sessionDao.setResult(job.sessionId, awemeId, BatchAnalysisItemEntity.SUCCEEDED,
                                    analysisId = result.analysisId, tags = suggestedTags)
                            }
                            true
                        },
                        onFailure = { err ->
                            if (err is CancellationException) throw err
                            failureReason = err.message?.take(160) ?: "AI 服务返回错误"
                            Log.e(TAG, "Analysis failed for $awemeId", err)
                            false
                        },
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    failureReason = e.message?.take(160) ?: "分析发生异常"
                    Log.e(TAG, "Exception during analysis for $awemeId", e)
                    false
                }
            }

            if (!success) {
                withContext(Dispatchers.IO) {
                    sessionDao.setResult(job.sessionId, awemeId, BatchAnalysisItemEntity.FAILED, failureReason)
                }
            }
            success
        }, onCompleted = { awemeId, success, done, count ->
            AiBatchAnalysisEvents.updateProgress(done = done, total = count)
            AiBatchAnalysisEvents.notifyItemDone(awemeId, success)
            updateProgress(done = done, total = count, indeterminate = false)
        })

        com.blitz.downloader.data.ThresholdReviewQueue.await(job.sessionId)
        withContext(Dispatchers.IO) { sessionDao.finish(job.sessionId) }
        AiBatchAnalysisEvents.notifyBatchFinished(summary.succeeded, summary.failed)
        notifyComplete(summary.succeeded, summary.failed)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.batch_tag_review_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.batch_tag_review_channel_desc)
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(this, BatchTagReviewActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            selectionKey?.let {
                putExtra(BatchReviewSelection.EXTRA, it)
                data = android.net.Uri.fromParts("batch-selection", it, null)
            }
        }
        val flag = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getActivity(this, 0, intent, flag)
    }

    private fun buildProgressNotification(
        done: Int,
        total: Int,
        indeterminate: Boolean,
    ): android.app.Notification {
        val text = if (indeterminate || total == 0) {
            getString(R.string.batch_tag_review_notif_preparing)
        } else {
            getString(R.string.batch_tag_review_notif_progress, done, total)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.batch_tag_review_notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .setProgress(if (indeterminate) 0 else total, done, indeterminate)
            .build()
    }

    private fun updateProgress(done: Int, total: Int, indeterminate: Boolean) {
        val notif = buildProgressNotification(done, total, indeterminate)
        NotificationManagerCompat.from(this).notify(FOREGROUND_ID, notif)
    }

    private fun notifyComplete(success: Int, failed: Int) {
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.batch_tag_review_notif_done_title))
            .setContentText(getString(R.string.batch_tag_review_notif_done_text, success, failed))
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent())
            .build()
        NotificationManagerCompat.from(this).notify(nextCompleteId(), notif)
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        scope.cancel()
        stopForegroundCompat()
        stopSelf(startId)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    data class BatchAnalysisJob(val sessionId: String, val awemeIds: List<String>)

    companion object {
        private fun batchOwner(id: String) = "analysis:$id"
        private const val TAG = "AiBatchAnalysisService"
        private const val CHANNEL_ID = "blitz_ai_batch_analysis"
        private const val FOREGROUND_ID = 2001
        private var completeIdSeq = 3000
        private fun nextCompleteId(): Int = ++completeIdSeq

        private val activeSessionIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fun isSessionActive(id: String): Boolean = id in activeSessionIds

        private val pendingJobs = ConcurrentLinkedQueue<BatchAnalysisJob>()

        /** 检查 AI 建议标签功能是否启用且配置了 API Key */
        fun isConfigured(context: Context): Boolean {
            return AppSettings.isAiSuggestionEnabled(context) &&
                AppSettings.getAiConnections(context).any { it.validationError == null }
        }

        /** 启动批量分析服务 */
        suspend fun start(context: Context, awemeIds: List<String>, sessionId: String, selectionKey: String? = null,
            prepare: suspend () -> Unit,
        ): Boolean {
            if (!isConfigured(context) || awemeIds.isEmpty() || activeSessionIds.isNotEmpty()) return false
            if (!AiWorkGate.acquire(batchOwner(sessionId))) return false
            val job = BatchAnalysisJob(sessionId, awemeIds.distinct())
            return try {
                // 取得批量工作所有权后再建立会话，避免被拒绝的启动清空已有审核资料。
                activeSessionIds.add(sessionId)
                prepare()
                pendingJobs.add(job)
                ContextCompat.startForegroundService(context, Intent(context, AiBatchAnalysisService::class.java)
                    .putExtra(BatchReviewSelection.EXTRA, selectionKey))
                AiBatchAnalysisEvents.setAnalyzing(true, job.awemeIds.size)
                true
            } catch (e: Exception) {
                pendingJobs.remove(job)
                activeSessionIds.remove(sessionId)
                AiWorkGate.release(batchOwner(sessionId))
                if (e is CancellationException) throw e
                Log.e(TAG, "Cannot start analysis service", e)
                false
            }
        }
    }
}
