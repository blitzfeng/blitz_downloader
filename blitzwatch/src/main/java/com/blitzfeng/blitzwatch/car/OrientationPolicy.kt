package com.blitzfeng.blitzwatch.car

import com.blitzfeng.blitzwatch.data.WatchSettings

internal fun WatchSettings.prefersPortrait(carMode: Boolean, smallestWidthDp: Int): Boolean =
    startupPortrait ?: (carMode || smallestWidthDp >= 600)

/** 随同一任务的 ViewModel 保留请求，系统忽略或重建窗口时不反复尝试。 */
internal class OrientationPolicy {
    private var lastRequest: Boolean? = null

    fun apply(portrait: Boolean, request: (Boolean) -> Unit) {
        if (lastRequest == portrait) return
        lastRequest = portrait
        request(portrait)
    }
}
