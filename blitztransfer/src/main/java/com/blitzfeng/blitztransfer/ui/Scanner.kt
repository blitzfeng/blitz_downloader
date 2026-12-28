package com.blitzfeng.blitztransfer.ui

import androidx.camera.core.CameraSelector
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.blitzfeng.core.designsystem.BlitzSpacing
import com.blitzfeng.core.pairing.PairingQr
import java.util.concurrent.Executors

@Composable
fun Scanner(onCancel: () -> Unit, result: (String?) -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val preview = remember { PreviewView(context) }
    Scaffold { padding ->
        Column(Modifier.padding(padding).padding(BlitzSpacing.content)) {
            Text("扫描接收端的二维码", style = MaterialTheme.typography.titleLarge)
            AndroidView({ preview }, Modifier.padding(vertical = BlitzSpacing.content).fillMaxWidth().weight(1f))
            TextButton(onCancel) { Text("取消扫码") }
        }
    }
    DisposableEffect(preview, lifecycle) {
        val executor = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        val camera = LifecycleCameraController(context)
        var done = false
        fun finish(value: String?) {
            if (done) return
            done = true
            result(value)
        }
        camera.initializationFuture.addListener({
            if (!done) runCatching {
                camera.initializationFuture.get()
                camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
                if (!camera.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    check(camera.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA))
                    camera.cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
                }
                camera.setImageAnalysisAnalyzer(executor) { image ->
                    try {
                        val y = image.planes.first()
                        val bytes = ByteArray(y.buffer.remaining()).also { y.buffer.get(it) }
                        PairingQr.scan(bytes, y.rowStride, image.width, image.height)?.let {
                            main.execute { finish(it) }
                        }
                    } finally {
                        image.close()
                    }
                }
                preview.controller = camera
                camera.bindToLifecycle(lifecycle)
            }.onFailure { finish(null) }
        }, main)
        onDispose {
            done = true
            camera.clearImageAnalysisAnalyzer()
            camera.unbind()
            preview.controller = null
            executor.shutdown()
        }
    }
}
