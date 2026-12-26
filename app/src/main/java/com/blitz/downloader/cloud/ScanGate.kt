package com.blitz.downloader.cloud

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.blitzfeng.core.pairing.Invitation
import com.blitzfeng.core.pairing.Outcome

internal enum class ScanAction { MISSING, NO_CAMERA, REQUEST, SCAN, DENIED }

internal fun scanAction(configured: Boolean, camera: Boolean, granted: Boolean, requested: Boolean = false) = when {
    !configured -> ScanAction.MISSING
    !camera -> ScanAction.NO_CAMERA
    granted -> ScanAction.SCAN
    requested -> ScanAction.DENIED
    else -> ScanAction.REQUEST
}

/** 在主线程串行处理相机回调。先释放预览，再接纳唯一一次识别结果。 */
internal class ScanGate(private val release: () -> Unit) : AutoCloseable {
    var closed = false
        private set

    fun accept(raw: String?, failure: (String) -> Unit, success: (Invitation) -> Unit) {
        if (closed) return
        close()
        val qr = raw?.let(Invitation::parse)
        when {
            raw == null -> failure("无法启动相机，请检查权限或在设备上手动配置")
            qr == null -> failure(Outcome.INVALID.hint)
            else -> success(qr)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        release()
    }
}

/** 权限弹窗会暂停 Activity。结果与恢复事件都到达才消费，停止后旧结果失效。 */
internal class CameraPermission(private val lifecycle: Lifecycle, private val consume: (Boolean) -> Unit) :
    DefaultLifecycleObserver {
    var requesting by mutableStateOf(false)
        private set
    private var result: Boolean? = null

    fun begin(): Boolean {
        if (requesting || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        requesting = true
        lifecycle.addObserver(this)
        return true
    }

    fun returned(granted: Boolean) {
        if (!requesting || result != null) return
        result = granted
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) deliver()
    }

    override fun onResume(owner: LifecycleOwner) = deliver()
    override fun onStop(owner: LifecycleOwner) = cancel()
    override fun onDestroy(owner: LifecycleOwner) = cancel()

    private fun deliver() {
        val granted = result ?: return
        cancel()
        consume(granted)
    }

    fun cancel() {
        lifecycle.removeObserver(this)
        requesting = false
        result = null
    }
}
