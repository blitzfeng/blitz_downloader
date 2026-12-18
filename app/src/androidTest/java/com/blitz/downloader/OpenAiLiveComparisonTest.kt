package com.blitz.downloader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.config.AiService
import com.blitz.downloader.config.AppSettings
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** 仅明确指定测试类并传入授权参数时联网。所有画面及标签在测试内合成。 */
class OpenAiLiveComparisonTest {
    @Test fun compare() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("openAiPaidComparison") == "confirmed")
        val runner = InstrumentationRegistry.getInstrumentation()
        val config = AppSettings.getAiConnections(runner.targetContext).first { it.service == AiService.OPENAI }
        check(config.validationError == null) { "OpenAI 尚未配置" }
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false)
            .callTimeout(90, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()
        fun note(value: String) = runner.sendStatus(2, Bundle().apply { putString("stream", "\n$value\n") })
        fun send(path: String, body: RequestBody?, name: String): JSONObject {
            val request = Request.Builder().url("https://api.openai.com/v1/$path")
                .header("Authorization","Bearer ${config.apiKey}")
                .apply { if (body == null) delete() else post(body) }.build()
            val start = System.nanoTime()
            return client.newCall(request).execute().use { response ->
                val json = runCatching { JSONObject(response.body!!.string()) }.getOrNull()
                val error = json?.optJSONObject("error")?.optString("code").orEmpty()
                    .takeIf { it.matches(Regex("[a-z_]+")) }.orEmpty()
                val u = json?.optJSONObject("usage")
                val d = u?.optJSONObject("input_tokens_details")
                note("$name http=${response.code} code=$error bytes=${body?.contentLength()} ms=${(System.nanoTime()-start)/1000000} " +
                    "in=${u?.opt("input_tokens")} read=${d?.opt("cached_tokens")} write=${d?.opt("cache_write_tokens")} " +
                    "out=${u?.opt("output_tokens")} tier=${json?.opt("service_tier")}")
                check(response.isSuccessful && json != null) { "请求失败，HTTP ${response.code}" }
                json
            }
        }
        fun jpeg(n: Int): ByteArray {
            val bmp = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawColor(Color.WHITE)
            c.drawCircle(256f,256f,60f+n*16,Paint().apply { color=Color.BLUE })
            return ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG,90,out)
                bmp.recycle()
                out.toByteArray()
            }
        }
        fun inline(bytes: ByteArray) = "data:image/jpeg;base64," + Base64.encodeToString(bytes,Base64.NO_WRAP)
        fun image(key: String, value: String) = JSONObject().put("type","input_image").put(key,value).put("detail","high")
        fun text(s: String, end: Boolean = false) = JSONObject().put("type","input_text").put("text",s).apply {
            if (end) put("prompt_cache_breakpoint",JSONObject().put("mode","explicit"))
        }
        val fixed = "比较参考圆和当前圆，只回答大于、等于或小于。下列为辅助词表。\n" +
            (1..78).joinToString("\n") { "标签 $it 对应半径 ${it+40} 像素的蓝色实心圆。仅考虑主体，忽略背景。" }
        val ref = jpeg(3)
        note("model=${config.model}")
        val run = java.util.UUID.randomUUID().toString().take(8)
        var id: String? = null
        try {
            for (group in 0..2) {
                if (group == 2) {
                    val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("purpose","vision").addFormDataPart("expires_after[anchor]","created_at")
                        .addFormDataPart("expires_after[seconds]","3600")
                        .addFormDataPart("file","circle.jpg",ref.toRequestBody("image/jpeg".toMediaType())).build()
                    id = send("files",multipart,"sync").getString("id")
                    check(id.matches(Regex("file-[a-zA-Z0-9_-]+")))
                }
                for (n in 1..5) {
                    val content = JSONArray()
                    val dynamic = "当前作品编号 $n"
                    if (group == 0) content.put(text(dynamic))
                    content.put(text("测试批次 $run-$group\n$fixed",group != 0))
                    content.put(if (group == 2) image("file_id",checkNotNull(id)) else image("image_url",inline(ref)))
                    content.put(text("以上为参考图。",group != 0))
                    if (group != 0) content.put(text(dynamic))
                    content.put(image("image_url",inline(jpeg(n))))
                    val data = JSONObject().put("model",config.model).put("store",false)
                        .put("input",JSONArray().put(JSONObject().put("role","user").put("content",content)))
                    if (group != 0) data.put("prompt_cache_options",JSONObject().put("mode","explicit"))
                    send("responses",data.toString().toRequestBody("application/json".toMediaType()),"G$group-$n")
                }
            }
        } finally {
            if (id != null && id.matches(Regex("file-[a-zA-Z0-9_-]+"))) {
                check(send("files/$id",null,"cleanup").getBoolean("deleted"))
            }
        }
    }
}
