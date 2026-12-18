package com.blitz.downloader

import android.media.*
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.config.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** 只在明确指定付费参数时使用测试目录内生成的移动方块，不读用户媒体。 */
class OpenAiVideoLiveTest {
    private fun generate(file: File, distance: Int) {
        val codec = MediaCodec.createEncoderByType("video/avc")
        val mux = MediaMuxer(file.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val format = MediaFormat.createVideoFormat("video/avc",320,240).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_FRAME_RATE,10)
                setInteger(MediaFormat.KEY_BIT_RATE,300000)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1)
            }
            codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var track = -1
            var i = 0
            while (true) {
                if (i <= 40) {
                    val slot = codec.dequeueInputBuffer(10000)
                    if (slot >= 0) {
                        val b = codec.getInputBuffer(slot)!!
                        b.clear()
                        val x = 20 + i*distance/40
                        val bytes = ByteArray(320*240*3/2) { if (it < 320*240) 30 else 128.toByte() }
                        for (y in 90..149) bytes.fill(220.toByte(),320*y+x,320*y+x+60)
                        b.put(bytes)
                        codec.queueInputBuffer(slot,0,if(i==40) 0 else bytes.size,i*100000L,if(i==40) 4 else 0)
                        i++
                    }
                }
                val index = codec.dequeueOutputBuffer(info,10000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = mux.addTrack(codec.outputFormat)
                    mux.start()
                } else if (index >= 0) {
                    if (info.flags and 2 == 0 && info.size>0) mux.writeSampleData(track,codec.getOutputBuffer(index)!!,info)
                    codec.releaseOutputBuffer(index,false)
                    if (info.flags and 4 != 0) break
                }
            }
            mux.stop()
        } finally { codec.release(); mux.release() }
    }

    @Test(timeout = 480000) fun syntheticOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("paidSyntheticVideo") == "yes")
        val runner = InstrumentationRegistry.getInstrumentation()
        val key = AppSettings.getAiConnections(runner.targetContext).single { it.service == AiService.OPENAI }.apiKey
        check(key.isNotBlank())
        val http = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false)
            .readTimeout(120,TimeUnit.SECONDS).callTimeout(140,TimeUnit.SECONDS).build()
        fun note(s:String) = runner.sendStatus(2, Bundle().apply { putString("stream","\nVIDEO $s\n") })
        fun send(path:String, body:RequestBody?, label:String):JSONObject {
            val start=System.nanoTime()
            val req=Request.Builder().url("https://api.openai.com/v1/$path").header("Authorization","Bearer $key")
                .apply { if(body!=null) post(body) else delete() }.build()
            return http.newCall(req).execute().use {
                val obj=runCatching { JSONObject(it.body!!.string()) }.getOrNull()
                val err=obj?.optJSONObject("error")?.optString("code")?.takeIf { v -> v.matches(Regex("[a-z_]+")) }
                val u=obj?.optJSONObject("usage")
                val d=u?.optJSONObject("input_tokens_details")
                note("$label http=${it.code} error=$err bytes=${body?.contentLength()} ms=${(System.nanoTime()-start)/1000000} input=${u?.opt("input_tokens")} read=${d?.opt("cached_tokens")} write=${d?.opt("cache_write_tokens")} output=${u?.opt("output_tokens")}")
                check(it.isSuccessful && obj!=null)
                obj
            }
        }
        val files=linkedMapOf<String,String>()
        val dir=runner.targetContext.cacheDir
        val recommended = mutableMapOf<String,MutableList<Int>>()
        val observed = mutableMapOf<String,MutableSet<Int>>()
        try {
            for ((role,dist) in linkedMapOf("upper" to 215,"lower" to 50,"current" to 145)) {
                val f=File.createTempFile("fixture",".mp4",dir)
                try {
                    generate(f,dist)
                    val part=MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("purpose","user_data").addFormDataPart("expires_after[anchor]","created_at")
                        .addFormDataPart("expires_after[seconds]","3600")
                        .addFormDataPart("file","fixture.mp4",f.asRequestBody("video/mp4".toMediaType())).build()
                    files[role]=send("files",part,role).getString("id")
                } finally { f.delete() }
                if (files.size<2) continue
                val parts=JSONArray()
                for ((name,id) in files) {
                    parts.put(JSONObject().put("type","input_text").put("text",name))
                    parts.put(JSONObject().put("type","input_video_reference").put("execution","server").put("file_id",id))
                }
                parts.put(JSONObject().put("type","input_text").put("text",
                    "逐条用 video_read 读取每条视频至少两个不同时刻的画面。upper 为移动幅度达标，lower 为略低。"+
                    (if(files.size==2) "学习两者差异并为每侧推荐代表时刻。" else "判断 current 是否达到 upper 的移动幅度。")+
                    "只输出 JSON，rule 填简短依据，verdict 填学习或达标或略低或证据不足，evidence 为按角色索引的实际已读整数毫秒数组，representativeFrames 为含 role、ms、reason 的数组。"))
                val data=JSONObject().put("model","gpt-6.3-astra").put("store",false)
                    .put("input",JSONArray().put(JSONObject().put("role","user").put("content",parts)))
                    .put("tools",JSONArray().put(JSONObject().put("type","video_read").put("execution","server")))
                val out=send("responses",data.toString().toRequestBody("application/json".toMediaType()),"n=${files.size}").getJSONArray("output")
                val calls=mutableMapOf<String,String>()
                for(i in 0 until out.length()) {
                    val item=out.getJSONObject(i)
                    val call=item.optString("call_id")
                    when(item.getString("type")) {
                        "video_read_call" -> {
                            val role=files.entries.find { it.value==item.optString("file_id") || it.value==item.optString("video_id") }?.key
                            note("call role=$role fields=${item.keys().asSequence().toList()}")
                            if (role!=null) calls[call]=role
                        }
                        "video_read_call_output" -> {
                            val frames=item.optJSONObject("output")?.optJSONArray("frames")
                            val times=(0 until (frames?.length()?:0)).map { frames!!.getJSONObject(it).optDouble("timestamp_seconds") }
                            calls[call]?.let { role -> observed.getOrPut(role){mutableSetOf()}.addAll(times.map { Math.round(it*1000).toInt() }) }
                            note("frames role=${calls[call]} times=$times")
                        }
                        "message" -> {
                            val json=JSONObject(item.getJSONArray("content").getJSONObject(0).getString("text").trim().removePrefix("```json").removeSuffix("```"))
                            val verdict=json.optString("verdict").takeIf { it in listOf("学习","达标","略低","证据不足") }
                            if (files.size==2) json.optJSONArray("representativeFrames")?.let { frames ->
                                for (j in 0 until frames.length()) {
                                    val entry = frames.getJSONObject(j)
                                    val role = entry.optString("role")
                                    val ms = entry.optInt("ms",-1)
                                    if (ms in observed[role].orEmpty()) recommended.getOrPut(role){mutableListOf()}.add(ms)
                                }
                            }
                            note("verdict=$verdict candidates=${json.optJSONArray("representativeFrames")?.length()} roles=${json.getJSONObject("evidence").length()}")
                        }
                    }
                }
            }
        } finally {
            var deleted=0
            files.values.forEach { id ->
                if(id.matches(Regex("file-[A-Za-z0-9_-]+")) && runCatching { send("files/$id",null,"delete").getBoolean("deleted") }.getOrDefault(false)) deleted++
            }
            check(deleted==files.size)
        }
        if (InstrumentationRegistry.getArguments().getString("paidFrames") != "yes") return
        val model=AppSettings.getAiConnections(runner.targetContext).single { it.service==AiService.OPENAI }.model
        note("model=$model recommended=$recommended")
        val run=java.util.UUID.randomUUID().toString().take(8)
        val uploaded=linkedMapOf<String,String>()
        fun frame(file:File,ms:Int):ByteArray {
            val reader=MediaMetadataRetriever()
            return try {
                reader.setDataSource(file.path)
                val bmp=reader.getFrameAtTime(ms*1000L,MediaMetadataRetriever.OPTION_CLOSEST)!!
                java.io.ByteArrayOutputStream().use { out ->
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG,90,out)
                    bmp.recycle()
                    out.toByteArray()
                }
            } finally { reader.release() }
        }
        val fixture=linkedMapOf<String,File>()
        try {
            for ((role,distance) in linkedMapOf("upper" to 215,"lower" to 50,"current" to 145)) {
                val file=File.createTempFile("frames",".mp4",dir)
                fixture[role]=file
                generate(file,distance)
            }
            val current=android.util.Base64.encodeToString(frame(fixture.getValue("current"),3000),android.util.Base64.NO_WRAP)
            for(group in 0..2) {
                val content=JSONArray()
                fun text(s:String,end:Boolean=false) = JSONObject().put("type","input_text").put("text",s).apply {
                    if(end) put("prompt_cache_breakpoint",JSONObject().put("mode","explicit"))
                }
                val fixed="批次 $run-$group 比较当前方块和两侧，位置更接近哪组？只答 upper 或 lower。\n"+
                    (1..75).joinToString("\n") { "辅助标签 $it 表示水平坐标 ${it*3} 像素，忽略背景，方块中心为准。" }
                content.put(text(fixed,true))
                for(role in listOf("upper","lower")) {
                    val times=when(group) {
                        0 -> listOf(2000)
                        1 -> listOf(2000,500,3500)
                        else -> (recommended.getValue(role)+listOf(2000,500,3500)).distinct().take(3)
                    }
                    note("G$group $role $times")
                    for(ms in times) {
                        val id=uploaded.getOrPut("$role-$ms") {
                            val body=MultipartBody.Builder().setType(MultipartBody.FORM)
                                .addFormDataPart("purpose","vision").addFormDataPart("expires_after[anchor]","created_at")
                                .addFormDataPart("expires_after[seconds]","3600")
                                .addFormDataPart("file","frame.jpg",frame(fixture.getValue(role),ms).toRequestBody("image/jpeg".toMediaType())).build()
                            send("files",body,"upload$group").getString("id")
                        }
                        content.put(text("$role $ms ms"))
                        content.put(JSONObject().put("type","input_image").put("detail","high").put("file_id",id))
                    }
                }
                content.put(text("参考结束。",true))
                for(n in 1..5) {
                    val inputs=JSONArray(content.toString()).put(text("当前作品 $n"))
                        .put(JSONObject().put("type","input_image").put("detail","high").put("image_url","data:image/jpeg;base64,$current"))
                    val body=JSONObject().put("model",model).put("store",false)
                        .put("prompt_cache_options",JSONObject().put("mode","explicit"))
                        .put("input",JSONArray().put(JSONObject().put("role","user").put("content",inputs)))
                    send("responses",body.toString().toRequestBody("application/json".toMediaType()),"G$group-$n")
                }
            }
        } finally {
            fixture.values.forEach { it.delete() }
            check(uploaded.values.count { id ->
                id.matches(Regex("file-[A-Za-z0-9_-]+")) && runCatching { send("files/$id",null,"cleanup").getBoolean("deleted") }.getOrDefault(false)
            }==uploaded.size)
        }
    }
}
