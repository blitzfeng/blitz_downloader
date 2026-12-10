package com.blitz.downloader.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.R
import com.blitz.downloader.activity.MediaRecoveryActivity
import com.blitz.downloader.data.LocalAuthorPlan
import com.blitz.downloader.data.LocalAlbumPlan
import com.blitz.downloader.data.prepareLocalAlbum
import com.blitz.downloader.data.MediaRecoveryRepository
import com.blitz.downloader.data.RecoveryPreview
import com.blitz.downloader.data.db.RecoveryCandidate
import com.blitz.downloader.model.RecoveryInputs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicReference

class MediaRecoveryService : Service() {
    enum class Action { SCAN, QUERY, MATCH }
    sealed interface Command {
        data class Task(val action: Action, val session: String) : Command
        data class ConfirmAndWrite(val candidate: RecoveryCandidate, val selection: RecoveryInputs) : Command
        data class WriteConfirmed(val candidates: List<RecoveryCandidate>) : Command
        data class WriteLocalAuthor(val plan: LocalAuthorPlan) : Command
        data class WriteLocalAlbum(val plan: LocalAlbumPlan) : Command
        data class WritePreview(val preview: RecoveryPreview) : Command
    }

    companion object {
        private const val channel = "media_recovery"
        private const val notificationId = 7026
        private val pending = AtomicReference<Command?>(null)
        val running = MutableStateFlow(false)
        val message = MutableStateFlow("")
        val writeSummary = MutableStateFlow("")
        fun start(context: Context, command: Command) {
            check(pending.compareAndSet(null,command)) { "已有恢复任务在执行，请稍后重试" }
            try { ContextCompat.startForegroundService(context,Intent(context,MediaRecoveryService::class.java)) }
            catch (e: Exception) { pending.compareAndSet(command,null); throw e }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "pause") {
            job?.cancel() ?: stopSelf(startId)
            return START_NOT_STICKY
        }
        val cmd = pending.get()
        if (cmd == null) { stopSelf(startId); return START_NOT_STICKY }
        if (job != null) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(channel,"失联记录恢复",NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this,0,Intent(this,MediaRecoveryActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val pause = PendingIntent.getService(this,0,Intent(this,MediaRecoveryService::class.java).setAction("pause"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        startForeground(notificationId,NotificationCompat.Builder(this,channel).setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.media_recovery_title)).setContentText("任务进行中，点击查看进度")
            .setContentIntent(open).addAction(android.R.drawable.ic_media_pause,"暂停",pause).setOngoing(true).build())
        running.value = true
        message.value = ""
        writeSummary.value = ""
        val repo = (application as BlitzApp).mediaRecovery
        job = scope.launch {
            try {
                when (cmd) {
                    is Command.Task -> when (cmd.action) {
                        Action.SCAN -> repo.scan()
                        Action.QUERY -> repo.query(cmd.session)
                        Action.MATCH -> repo.match(cmd.session)
                    }
                    is Command.ConfirmAndWrite -> {
                        val reviewed = repo.review(cmd.candidate, true, cmd.selection)
                        write(repo, repo.writer.preview(listOf(reviewed)))
                    }
                    is Command.WriteConfirmed -> {
                        // 过期的旧确认可以通过重新加载作品资料续用，保留其原始选择。
                        val current = cmd.candidates.filter { candidate ->
                            repo.dao.work(candidate.sessionId,candidate.awemeId)?.let { repo.canWrite(it, candidate) } == true
                        }
                        val deferred = cmd.candidates.size - current.size
                        if (current.isNotEmpty()) write(repo, repo.writer.preview(current))
                        if (deferred > 0) writeSummary.value = listOf(writeSummary.value,
                            "有 ${deferred} 条确认需要刷新作品资料，请用原账号刷新这些作品的资料后重试。")
                            .filter(String::isNotBlank).joinToString(" ")
                    }
                    is Command.WriteLocalAuthor -> write(repo, repo.localAuthor.prepareConfirmed(cmd.plan))
                    is Command.WriteLocalAlbum -> write(repo, repo.prepareLocalAlbum(cmd.plan))
                    is Command.WritePreview -> write(repo, cmd.preview)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message.value = e.localizedMessage?.take(150) ?: "任务中断，请重试" }
            finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    pending.compareAndSet(cmd,null)
                    running.value = false
                    job = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }
    private suspend fun write(repo: MediaRecoveryRepository, preview: RecoveryPreview) {
        try {
            repo.writer.commit(preview)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val batches = preview.parts.mapNotNull { repo.dao.batch(it) }
            val reason = batches.firstOrNull { it.state == "FAILED" }?.errorCode?.takeIf(String::isNotBlank)
                ?: e.localizedMessage ?: "写入失败，请重试"
            throw IllegalStateException("本次已写入 ${batches.sumOf { it.inserted }} 条。$reason", e)
        }
        val batches = preview.parts.map { checkNotNull(repo.dao.batch(it)) }
        writeSummary.value = "已写入 ${batches.sumOf { it.inserted }} 条，已存在 ${batches.sumOf { it.skipped }} 条。"
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
