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
    fun openBackup() = context.startActivity(Intent(context, CloudActivity::class.java))

    IconButton(enabled = !submitting, onClick = {
        if (submitting) return@IconButton
        submitting = true
        scope.launch(Dispatchers.Main.immediate) {
            val result = try {
                withContext(Dispatchers.IO) {
                    CloudStore(context.applicationContext as BlitzApp).backupChanges()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message("无法启动备份，请检查网盘备份设置")
                return@launch
            } finally {
                submitting = false
            }
            when (result) {
                QuickBackup.SETUP -> {
                    message("请先设置网盘并确认备份范围")
                    openBackup()
                }
                QuickBackup.BUSY -> openBackup()
                QuickBackup.QUEUED, QuickBackup.RESUMED -> {
                    message(if (result == QuickBackup.RESUMED) "已继续网盘备份" else "已安排增量备份")
                    requestNotifications()
                }
            }
        }
    }) {
        Icon(painterResource(R.drawable.ic_cloud_backup), stringResource(R.string.manage_backup_changes),
            tint = MaterialTheme.colorScheme.onPrimary)
    }
}
