package com.blitz.downloader.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.blitz.downloader.llm.ImagePart
import java.io.File

/**
 * AI 推断证据帧（关联图）的文件管理器。
 *
 * 职责：
 * 1. 证据帧图片在 `<存储根目录>/Download/bDouyin/covers/evidence` 下的落盘管理；
 * 2. 直接保存请求帧，只有封面沿用原有缩略策略；
 * 3. 单个视频最多保存 [MAX_EVIDENCE_PER_VIDEO] 张代表性关联图；
 * 4. 提供给多模态 Few-Shot 读取已沉淀关联图的轻量加载能力。
 */
object EvidenceFileManager {

    private const val TAG = "EvidenceFileManager"

    /** 相对外部存储根目录的相对子路径 */
    const val RELATIVE_EVIDENCE_SUBDIR: String = "Download/bDouyin/covers/evidence"

    /** 单个视频保留证据帧上限（兼顾 Accepted 与 Rejected） */
    const val MAX_EVIDENCE_PER_VIDEO: Int = 4

    /** 压缩质量 */
    private const val JPEG_QUALITY: Int = 80

    /**
     * 获取证据图存放的绝对目录：`<外部存储>/Download/bDouyin/covers/evidence`。
     */
    fun getEvidenceDir(rootDir: File = DownloadedMediaFileManager.getExternalStorageDirectorySafely()): File {
        val dir = File(rootDir, RELATIVE_EVIDENCE_SUBDIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    /**
     * 保存实际发送的证据帧，避免二次压缩。
     *
     * @param awemeId 视频 ID
     * @param frameIndex 对应的请求帧序号（0 为封面，1+ 为抽取的关键帧）
     * @param rawJpegBytes 原始图片 JPEG 数据
     * @return 本地相对路径（如 `Download/bDouyin/covers/evidence/12345_evidence_1.jpg`），失败返回 null
     */
    fun saveDownscaledEvidenceFrame(
        awemeId: String,
        frameIndex: Int,
        rawJpegBytes: ByteArray,
        rootDir: File = DownloadedMediaFileManager.getExternalStorageDirectorySafely(),
    ): String? {
        if (rawJpegBytes.isEmpty()) return null
        return try {
            val dir = getEvidenceDir(rootDir)
            val fileName = "${awemeId}_evidence_${frameIndex}.jpg"
            val targetFile = File(dir, fileName)

            if (frameIndex == 0) {
                val cover = BitmapFactory.decodeByteArray(rawJpegBytes, 0, rawJpegBytes.size) ?: return null
                val small = Bitmap.createScaledBitmap(cover, (cover.width / 2).coerceAtLeast(1),
                    (cover.height / 2).coerceAtLeast(1), true)
                try {
                    targetFile.outputStream().use { check(small.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)) }
                } finally {
                    if (small !== cover) small.recycle()
                    cover.recycle()
                }
            } else {
                targetFile.writeBytes(rawJpegBytes)
            }

            "$RELATIVE_EVIDENCE_SUBDIR/$fileName"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save evidence frame for $awemeId, frame $frameIndex", e)
            null
        }
    }

    /**
     * 读取指定相对路径的证据图为 [ImagePart]，供大模型多模态请求作为 Few-Shot 参考图使用。
     *
     * @param relativePath 如 `Download/bDouyin/covers/evidence/xxx.jpg`
     * @return 对应的 [ImagePart]，文件不存在或损坏时返回 null（供调用方优雅降级）
     */
    fun loadEvidenceImagePart(
        relativePath: String,
        rootDir: File = DownloadedMediaFileManager.getExternalStorageDirectorySafely(),
    ): ImagePart? {
        if (relativePath.isBlank()) return null
        val file = DownloadedMediaFileManager.resolveFile(relativePath, rootDir)
        if (!file.isFile || file.length() == 0L) return null
        return try {
            val bytes = file.readBytes()
            ImagePart(jpegBytes = AiFrameImage.forRequest(bytes), hasFace = false)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read evidence image: $relativePath", e)
            null
        }
    }

    /**
     * 删除指定视频下的所有证据图文件。
     */
    fun deleteEvidenceFiles(
        awemeId: String,
        rootDir: File = DownloadedMediaFileManager.getExternalStorageDirectorySafely(),
    ) {
        try {
            val dir = getEvidenceDir(rootDir)
            val prefix = "${awemeId}_evidence_"
            val files = dir.listFiles { f -> f.isFile && f.name.startsWith(prefix) }
            files?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete evidence files for $awemeId", e)
        }
    }
}
