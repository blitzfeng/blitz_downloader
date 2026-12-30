package com.blitz.core.nas

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 只读查询原生转发使用的同一次检测。布局、机型和 VPN 状态不参与判断。 */
internal object LoopbackPolicy {
    @JvmStatic private external fun nativeStatus(): Int

    val supported get() = BuildConfig.AUTO_LOOPBACK && BuildConfig.EASYTIER_PACKAGED &&
        "arm64-v8a" in Build.SUPPORTED_ABIS

    fun status(): Int? {
        if (!supported) return null
        return try {
            System.loadLibrary("easytier_android_jni")
            nativeStatus()
        } catch (_: LinkageError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun restricted(code: Int?) = code == 1 || code == 13

    fun summary(code: Int?) = when {
        restricted(code) -> "回环网卡绑定受限（$code） · 已启用车机兼容 · 本机转发免绑网卡"
        code == 0 -> "回环网卡绑定可用 · 标准组网"
        else -> "回环网卡检测未完成 · 保留标准组网"
    }
}

@Composable
internal fun LoopbackStatus() {
    if (!LoopbackPolicy.supported) return
    val summary by produceState("正在检测回环网卡") {
        value = withContext(Dispatchers.IO) { LoopbackPolicy.summary(LoopbackPolicy.status()) }
    }
    Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
