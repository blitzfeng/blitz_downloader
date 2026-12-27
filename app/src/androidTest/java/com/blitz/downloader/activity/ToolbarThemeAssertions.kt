package com.blitz.downloader.activity

import androidx.appcompat.app.AppCompatActivity
import com.blitz.downloader.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull

/** 直接检查启动后的 Activity，避免只验证资源表而漏掉 Manifest 或日夜覆盖。 */
internal fun AppCompatActivity.assertLightToolbarTheme() {
    assertNotNull(supportActionBar)
    val colors = obtainStyledAttributes(intArrayOf(androidx.appcompat.R.attr.colorPrimary, android.R.attr.background))
    try {
        assertEquals(getColor(R.color.color_primary), colors.getColor(0, 0))
        assertEquals(getColor(R.color.color_surface), colors.getColor(1, 0))
    } finally {
        colors.recycle()
    }
}
