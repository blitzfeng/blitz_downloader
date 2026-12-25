package com.blitzfeng.blitzwatch.playback

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong

internal enum class Axis { HORIZONTAL, VERTICAL }

internal class DirectionLock(private val slop: Float) {
    var axis: Axis? = null
        private set

    fun update(dx: Float, dy: Float): Axis? {
        if (axis == null && hypot(dx, dy) > slop) {
            axis = if (abs(dx) >= abs(dy)) Axis.HORIZONTAL else Axis.VERTICAL
        }
        return axis
    }

    fun step(dy: Float, threshold: Float): Boolean? =
        if (axis == Axis.VERTICAL && abs(dy) >= threshold) dy < 0 else null
}

// 横滑一屏最多两分钟。末端保留 1 ms，避免把拖到末尾解释为自然播完。
internal data class SeekRange(val start: Long, val duration: Long) {
    fun target(fraction: Float, absolute: Boolean): Long? {
        if (duration <= 0 || !fraction.isFinite()) return null
        val value = if (absolute) duration * fraction.toDouble()
            else start + minOf(duration, 120_000L) * fraction.toDouble()
        return value.roundToLong().coerceIn(0, duration - 1)
    }
}

internal fun videoScale(aspect: Float, canvas: Float, fill: Boolean): Float =
    if (!fill || aspect <= 0 || canvas <= 0) 1f else maxOf(aspect / canvas, canvas / aspect)
