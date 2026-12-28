package com.blitzfeng.blitztransfer

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.activity.viewModels
import androidx.compose.runtime.*
import androidx.activity.SystemBarStyle
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.blitzfeng.blitztransfer.data.sharedFiles
import com.blitzfeng.blitztransfer.data.canSaveDownloads
import com.blitzfeng.blitztransfer.ui.Scanner
import com.blitzfeng.blitztransfer.ui.TransferScreen
import com.blitzfeng.blitztransfer.viewmodel.TransferViewModel
import com.blitzfeng.core.designsystem.BlitzLightColorScheme
import com.blitzfeng.core.designsystem.BlitzTheme

class MainActivity : ComponentActivity() {
    private val model by viewModels<TransferViewModel>()
    private var scanning by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.light(0, 0))
        if (savedInstanceState == null) accept(intent)
        setContent {
            BlitzTheme(BlitzLightColorScheme) { Content() }
        }
    }

    override fun onResume() {
        super.onResume()
        if (model.state.value.receiving) model.refreshReceived()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        accept(intent)
    }

    private fun accept(intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return
        scanning = false
        model.add(runCatching { sharedFiles(intent) }.getOrDefault(emptyList()))
    }

    @Composable
    private fun Content() {
        val state by model.state.collectAsStateWithLifecycle()
        val view = LocalView.current
        DisposableEffect(state.active) {
            view.keepScreenOn = state.active
            onDispose { view.keepScreenOn = false }
        }
        val permission = rememberLauncherForActivityResult(RequestPermission()) {
            if (it) scanning = true else model.message("扫码需要相机权限，请在系统设置中允许使用相机")
        }
        val storage = rememberLauncherForActivityResult(RequestPermission()) {
            if (it) {
                model.refreshReceived()
                model.start()
            } else model.message("请允许存储权限，以便将文件保存到 Download/闪传/")
        }
        val files = rememberLauncherForActivityResult(OpenMultipleDocuments()) {
            if (it.isNotEmpty()) model.add(it)
        }
        val folder = rememberLauncherForActivityResult(OpenDocumentTree()) { it?.let(model::tree) }
        if (scanning) {
            BackHandler { scanning = false }
            Scanner(onCancel = { scanning = false }) {
                scanning = false
                if (it == null) model.message("相机不可用，请检查相机权限或使用另一台设备扫码")
                else model.scan(it)
            }
        } else {
            TransferScreen(state, model, scan = {
                if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                    scanning = true
                else permission.launch(Manifest.permission.CAMERA)
            }, receive = {
                if (canSaveDownloads()) model.start()
                else storage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }, pick = { tree ->
                try {
                    if (tree) folder.launch(null) else files.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    model.message("系统缺少文件选择器，可在其他应用中分享文件到闪传")
                }
            }, open = ::openFile)
        }
    }
}
