package com.blitzfeng.blitzwatch.playback

internal enum class Step(val label: String, val offset: Int) {
    PREVIOUS("上一条", -1), NEXT("下一条", 1),
}

internal data class SwitchTarget(val index: Int, val positionMs: Long, val play: Boolean)

/** 样片单条自动循环，手动切片在首尾环绕，和正式作品的播放顺序无关。 */
internal fun Step.target(current: Int, count: Int, play: Boolean): SwitchTarget? {
    if (count < 2 || current !in 0 until count) return null
    return SwitchTarget((current + offset + count) % count, 0L, play)
}

/** 会话可能只上报按下。按设备和键保留最近的按下周期，不依赖收到松开，也不做时间防抖。 */
internal class PressFilter {
    private data class Press(val device: Int, val key: Step, val downTime: Long)
    private var last: Press? = null

    fun accept(device: Int, key: Step, downTime: Long, down: Boolean, repeat: Int): Boolean {
        if (!down || repeat != 0) return false
        val press = Press(device, key, downTime)
        if (last == press) return false
        last = press
        return true
    }
}

internal fun canControl(
    enabled: Boolean,
    foreground: Boolean,
    hasFocus: Boolean,
    count: Int,
    failed: Boolean,
) = enabled && foreground && hasFocus && count > 1 && !failed
