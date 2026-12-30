package com.blitz.downloader.cloud

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberBackupNotificationRequest(): () -> Unit {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (!granted) Toast.makeText(context, "未开启通知，可在网盘备份页查看进度", Toast.LENGTH_LONG).show()
    }
    return {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
internal fun BackupShortcut() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val requestNotifications = rememberBackupNotificationRequest()
    var submitting by remember { mutableStateOf(false) }
    fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    fun openBackup(target: BackupTarget, prepare: Boolean = false) = context.startActivity(
        Intent(context, CloudActivity::class.java).putExtra(BackupTarget.EXTRA, target.name)
            .putExtra(CloudActivity.PREPARE_HOME, prepare)
    )

    IconButton(enabled = !submitting, onClick = {
        if (submitting) return@IconButton
        val target = BackupPolicy.selected(context)
        submitting = true
        scope.launch(Dispatchers.Main.immediate) {
            val result = try {
                withContext(Dispatchers.IO) {
                    CloudStore(context.applicationContext as BlitzApp, target).shortcut()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message("无法启动 ${target.title} 备份，请检查连接与授权")
                openBackup(target)
                return@launch
            } finally {
                submitting = false
            }
            when (result) {
                QuickBackup.SETUP -> {
                    message("请先设置 ${target.title} 连接并确认备份范围")
                    openBackup(target, prepare = true)
                }
                QuickBackup.REFRESH -> {
                    message("家庭授权尚未就绪，请刷新家庭授权")
                    openBackup(target, prepare = true)
                }
                QuickBackup.AUTHORIZE -> {
                    message("请核对本机备份权限并刷新家庭授权")
                    openBackup(target, prepare = true)
                }
                QuickBackup.PREPARE -> {
                    message("已获备份授权，请确认备份库和范围")
                    openBackup(target, prepare = true)
                }
                QuickBackup.BUSY -> openBackup(target)
                QuickBackup.QUEUED, QuickBackup.RESUMED -> {
                    message(if (result == QuickBackup.RESUMED) "已继续 ${target.title} 备份"
                        else "已安排 ${target.title} 增量备份")
                    requestNotifications()
                }
            }
        }
    }) {
        Icon(painterResource(R.drawable.ic_cloud_backup), stringResource(R.string.manage_backup_changes),
            tint = MaterialTheme.colorScheme.onPrimary)
    }
}
