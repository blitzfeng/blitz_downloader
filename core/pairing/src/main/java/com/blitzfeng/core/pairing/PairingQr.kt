package com.blitzfeng.core.pairing

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.BarcodeFormat

object PairingQr {
    const val SIZE = 640
    fun pixels(invitation: Invitation): IntArray = pixels(invitation.encode())

    internal fun pixels(text: String): IntArray {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, SIZE, SIZE)
        return IntArray(SIZE * SIZE) { if (matrix[it % SIZE, it / SIZE]) 0xff000000.toInt() else -1 }
    }

    fun scan(y: ByteArray, stride: Int, width: Int, height: Int) =
        scan(PlanarYUVLuminanceSource(y, stride, height, 0, 0, width, height, false))

    fun scan(rgb: IntArray) = scan(RGBLuminanceSource(SIZE, SIZE, rgb))

    private fun scan(source: LuminanceSource): String? {
        val image = BinaryBitmap(HybridBinarizer(source))
        val reader = QRCodeReader()
        // 先定位画面中的二维码。边缘完整的正向图还可直接按黑白模块采样。
        for (hint in listOf(DecodeHintType.TRY_HARDER, DecodeHintType.PURE_BARCODE)) {
            try {
                return reader.decode(image, mapOf(hint to true)).text
            } catch (_: Exception) {
                reader.reset()
            }
        }
        return null
    }
}
