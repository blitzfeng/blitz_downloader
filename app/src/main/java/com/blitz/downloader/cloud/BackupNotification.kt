package com.blitz.downloader.cloud

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import com.blitz.downloader.R

// 传输条包含正在上传的字节，核验数只统计成功文件。密文开销不能使进度提前到达 100%。
internal fun PublishProgress.transferPercent(total: Long): Int? {
    if (!state.startsWith("上传") || total <= 0 || bytes >= total) return null
    val pending = inFlight.coerceIn(0L, total - bytes)
    return ((bytes + pending).toDouble() / total * 100).toInt().coerceIn(0, 99)
}

internal class BackupNotification(private val context: Context, private val target: BackupTarget = BackupTarget.VPS) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val open = PendingIntent.getActivity(context, target.notificationId,
        Intent(context, CloudActivity::class.java).putExtra(BackupTarget.EXTRA, target.name)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private var lastPhase = ""
    private var lastUpdate = 0L

    fun foreground(): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "云备份", NotificationManager.IMPORTANCE_LOW))
        }
        val first = build("正在核对备份历史", "点按查看进度或暂停", null)
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(target.notificationId, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else ForegroundInfo(target.notificationId, first)
    }

    fun scan(done: Int, count: Int, now: Long) {
        if (!shouldUpdate("扫描", now)) return
        val percent = if (count > 0) (100L * done / count).toInt().coerceIn(0, 100) else null
        update(build("扫描本机作品", "已扫描 $done/$count 部作品", percent))
    }

    fun transfer(snapshot: PublishProgress, count: Int, total: Long, now: Long) {
        if (!shouldUpdate(snapshot.state.substringBefore(' '), now)) return
        fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
        val detail = buildString {
            append("已核验 ${snapshot.files}/$count 个文件 · 本轮上传 ${size(snapshot.sent)}")
            if (snapshot.bytesPerSecond > 0 && snapshot.state.startsWith("上传")) {
                append(" · ${size(snapshot.bytesPerSecond)}/秒")
            }
        }
        update(build(snapshot.state, detail, snapshot.transferPercent(total)))
    }

    private fun shouldUpdate(phase: String, now: Long): Boolean {
        if (phase == lastPhase && now - lastUpdate < 1000) return false
        lastPhase = phase
        lastUpdate = now
        return true
    }

    private fun build(stage: String, detail: String, percent: Int?): Notification =
        NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_cloud_backup)
            .setContentTitle(if (target == BackupTarget.HOME) "家庭 NAS 备份 · $stage" else "网盘备份 · $stage")
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setProgress(100, percent ?: 0, percent == null)
            .setSubText(percent?.let { "$it%" })
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()

    // 只更新 WorkManager 持有的前台通知，任务结束时由它统一撤下。
    private fun update(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try {
            manager.notify(target.notificationId, notification)
        } catch (_: SecurityException) {
            // 用户可以在任务运行中撤销通知权限，传输继续。
        }
    }

    companion object {
        const val ID = 28741
        private const val CHANNEL = "cloud"
    }
}
