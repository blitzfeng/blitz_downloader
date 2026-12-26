package com.blitz.downloader.cloud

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
