package com.blitzfeng.blitzwatch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import com.blitzfeng.blitzwatch.data.library.Cover
import java.io.ByteArrayOutputStream
import okio.ByteString.Companion.toByteString

internal fun ByteArray.reference(): Cover {
    val hash = toByteString().sha256().hex()
    return Cover("media/${hash.take(2)}/$hash.png", hash, size.toLong())
}

// 仅在测试进程绘制几何风景，模拟明暗不同的云端封面。
internal fun landscape(index: Int, width: Int = 320): ByteArray {
    val bitmap = Bitmap.createBitmap(width, width * 3 / 2, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.scale(width / 320f, width / 320f)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val hue = (index * 47 + 210) % 360f
    fun tone(s: Float, v: Float) = Color.HSVToColor(floatArrayOf(hue, s, v))
    paint.shader = LinearGradient(0f, 0f, 0f, 360f, tone(0.8f, 0.65f),
        if (index % 2 == 0) 0xffffac77.toInt() else 0xffffedab.toInt(), Shader.TileMode.CLAMP)
    canvas.drawPaint(paint)
    paint.shader = null
    paint.color = 0xfffff1bc.toInt()
    canvas.drawCircle(70f + (index * 59 % 180), 120f + index * 8, 42f + index, paint)
    repeat(4) { layer ->
        val ridge = Path().apply {
            moveTo(0f, 480f)
            for (i in 0..8) {
                val y = 224f + 54 * layer - (index * 39 + i * 73 + layer * 27) % 121
                lineTo(i * 40f, y)
            }
            lineTo(320f, 480f)
            close()
        }
        paint.color = tone(0.4f + layer * 0.12f, 0.82f - layer * 0.19f)
        canvas.drawPath(ridge, paint)
    }
    return ByteArrayOutputStream().also {
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        bitmap.recycle()
    }.toByteArray()
}
