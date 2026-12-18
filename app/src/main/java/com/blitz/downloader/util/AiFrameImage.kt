package com.blitz.downloader.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.config.AppSettings
import java.io.ByteArrayOutputStream

internal object AiFrameImage {
    val divisor get() = AppSettings.aiImageDivisor(BlitzApp.instance)

    // 在 JPEG 注释段记录已应用的比例，历史案例和诊断附件复制后仍能避免重复缩放。
    private val marker = byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, 8) + "Blitz".toByteArray()

    fun encode(bitmap: Bitmap, divisor: Int = this.divisor, previous: Int = 1): ByteArray {
        val factor = divisor / previous
        val resized = if (factor == 1) bitmap else Bitmap.createScaledBitmap(bitmap,
            (bitmap.width / factor).coerceAtLeast(1), (bitmap.height / factor).coerceAtLeast(1), true)
        return try {
            val stream = ByteArrayOutputStream()
            check(resized.compress(Bitmap.CompressFormat.JPEG, 95, stream))
            val jpeg = stream.toByteArray()
            ByteArray(jpeg.size + marker.size + 1).also {
                jpeg.copyInto(it, 0, 0, 2)
                marker.copyInto(it, 2)
                it[2 + marker.size] = divisor.toByte()
                jpeg.copyInto(it, 3 + marker.size, 2)
            }
        } finally {
            if (resized !== bitmap) resized.recycle()
        }
    }

    // 没有标记的是旧版小图或封面，保留其已有尺寸。
    fun isFrame(bytes: ByteArray) = bytes.size > 2 + marker.size &&
        bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() &&
        marker.indices.all { bytes[2 + it] == marker[it] }

    fun forRequest(bytes: ByteArray, divisor: Int = this.divisor): ByteArray {
        if (!isFrame(bytes)) return bytes
        val previous = bytes[2 + marker.size].toInt()
        if (previous !in listOf(1, 2, 4) || previous >= divisor) return bytes
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return bytes
        return try { encode(bitmap, divisor, previous) } finally { bitmap.recycle() }
    }
}
