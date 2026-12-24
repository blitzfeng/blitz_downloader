package com.blitzfeng.blitzwatch.ui

import com.blitzfeng.blitzwatch.data.Appearance
import com.blitzfeng.blitzwatch.data.LayoutMode
import com.blitzfeng.blitzwatch.data.WatchSettings

internal data class DisplayMode(val car: Boolean, val dark: Boolean)

/** 使用扣除系统栏和刘海后的窗口，键盘只影响内容避让。解析结果不覆盖自动偏好。 */
internal fun WatchSettings.resolve(widthDp: Int, heightDp: Int, systemDark: Boolean) = DisplayMode(
    car = when (layout) {
        LayoutMode.AUTO -> minOf(widthDp, heightDp) >= 600
        LayoutMode.CAR -> true
        LayoutMode.PHONE -> false
    },
    dark = isDark(systemDark),
)

internal fun WatchSettings.isDark(systemDark: Boolean) = when (appearance) {
    Appearance.SYSTEM -> systemDark
    Appearance.DARK -> true
    Appearance.LIGHT -> false
}
