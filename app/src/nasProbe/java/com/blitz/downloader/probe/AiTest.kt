package com.blitz.downloader.probe

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import com.blitz.downloader.R
import com.blitz.downloader.config.*
import com.blitz.downloader.data.*
import com.blitz.downloader.llm.WirePart
import com.blitz.downloader.llm.providers.*
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.File

internal fun matchesMotion(text: String): Boolean = runCatching {
    val answer = JsonParser.parseString(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()).asJsonObject
    answer["first"].asString == "left" && answer["last"].asString == "right"
}.getOrDefault(false)

// 同步上传返回文件 ID 后立即进入保护区，取消或超时都不能跳过删除。
internal suspend fun withProbeVideo(
    file: File, key: String, api: FileTransport,
    cleanup: (String) -> Unit, analyze: suspend (String) -> Unit
) {
    currentCoroutineContext().ensureActive()
    val ref = api.upload(key, OpenAiMedia.mp4(file, FileUse.COMPARISON), 3600)
    val deleted: Boolean
    try {
        currentCoroutineContext().ensureActive()
        analyze(ref.id)
    } finally {
        // 调用方在 IO 协程中运行。删除失败单列展示，保留分析失败或取消的原始结果。
        deleted = withContext(NonCancellable) {
            try {
                api.delete(key, ref.id)
                true
            } catch (_: Exception) {
                false
            }
        }
        cleanup(if (deleted) "临时文件已清理" else "临时文件删除未确认，已请求一小时过期")
    }
    currentCoroutineContext().ensureActive()
    if (!deleted) throw ProbeFailure("视频分析成功，临时文件删除未确认")
}

internal class AiTest(
    private val context: Context, private val config: AiConnectionConfig,
    private val video: Boolean, private val status: (String) -> Unit, private val cleanup: (String) -> Unit
) {
    suspend fun analyze(begin: () -> Unit, end: () -> Unit) {
        val file = File.createTempFile("motion",".mp4",context.cacheDir)
        try {
            context.resources.openRawResource(R.raw.probe_motion).use { src ->
                file.outputStream().use { src.copyTo(it) }
            }
            if (video) {
                require(config.service == AiService.OPENAI)
                val role = ThresholdVideoProtocol.UPPER
                status("上传合成短片")
                withProbeVideo(file, config.apiKey, OpenAiFiles(), cleanup) { id ->
                    status("短片已上传，等待视频分析")
                    begin()
                    try {
                        ThresholdVideoProtocol.request(config.apiKey, mapOf(role to id), mapOf(role to 2000L),
                            "合成几何画面。按可见位置变化记录，不推断人物。") {}
                    } finally { end() }
                }
                return
            }
            val open = config.service == AiService.OPENAI
            val parts = mutableListOf(WirePart(text =
                """两帧按时间排列。分别判断红色方块位于画面左侧还是右侧。仅输出 JSON，键 first 和 last，值只能为 left 或 right。"""))
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.path)
                for (time in listOf(250000L,1500000L)) {
                    val bitmap = retriever.getFrameAtTime(time,MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: throw ProbeFailure("合成视频抽帧失败")
                    val jpg = ByteArrayOutputStream()
                    try { check(bitmap.compress(Bitmap.CompressFormat.JPEG,90,jpg)) }
                    finally { bitmap.recycle() }
                    parts += WirePart(bytes=jpg.toByteArray(),detail=if (open) "high" else "MEDIA_RESOLUTION_MEDIUM")
                }
            } finally { retriever.release() }
            status("已抽取两帧，等待模型识别")
            begin()
            val result = try {
                if (open) OpenAiProvider(config).diagnose(parts,false,false,null)
                else GeminiProvider(config).diagnose(parts,false)
            } finally { end() }
            if (!matchesMotion(result.text)) throw ProbeFailure("服务已响应，画面顺序或 JSON 未通过校验")
        } finally { file.delete() }
    }
}
