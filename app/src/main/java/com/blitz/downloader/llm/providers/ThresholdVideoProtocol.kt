package com.blitz.downloader.llm.providers

import com.blitz.downloader.model.ThresholdBasis
import com.blitz.downloader.llm.AiAnalysisLogFormatter
import com.blitz.downloader.llm.OpenAiUsage
import com.google.gson.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToLong

internal data class VideoMoment(val role: String, val ms: Long, val reason: String)
internal data class VideoFinding(
    val rule: String, val verdict: String, val evidence: Map<String,List<Long>>,
    val frames: List<VideoMoment>, val rejected: Int, val usage: OpenAiUsage,
    // 旧节点没有该字段，rule 可能混有当时的偏好，不能当作独立观察。
    val observations: Map<String,String>? = null,
)
internal class VideoFailure(val detail: String) : Exception(detail)

internal object ThresholdVideoProtocol {
    const val MODEL = "gpt-6.3-astra"
    const val UPPER = "upper"
    const val LOWER = "lower"
    const val CURRENT = "current"
    val titles = linkedMapOf(UPPER to "刚达标", LOWER to "略低", CURRENT to "当前作品",
        "UPPER_EXTRA" to "补充刚达标", "LOWER_EXTRA" to "补充略低", "EXCELLENT" to "优秀案例")
    private val gson = Gson()
    private val client by lazy { OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false)
        .callTimeout(120,TimeUnit.SECONDS).readTimeout(110,TimeUnit.SECONDS).build() }

    fun body(files: Map<String,String>, context: String): String {
        val compare = CURRENT in files
        val single = files.keys.singleOrNull()
        require(files.values.distinct().size == files.size)
        require(if (single != null) single in titles && single != CURRENT
            else files.keys == if (compare) setOf(UPPER,LOWER,CURRENT) else setOf(UPPER,LOWER))
        val evidence = gson.toJson(files.keys.associateWith { listOf(0,500) })
        val first = files.keys.first()
        val observed = if (compare) "" else "\"observations\":" +
            gson.toJson(files.keys.associateWith { "可见事实" }) + ","
        val prompt = """
            逐个使用 video_read 读取每条视频的多个时刻，只用画面。观察连续动作、变化和持续性。不要推断未读片段。
            ${if (single != null) "本次仅提供 $single（${titles[single]}），仅分析本条的动态特点。优秀案例只说明亮点，不得抬高门槛。不得推断其他视频内容。" else "upper 是刚达标的最低标准，lower 是接近但略低。"}以下资料仅作证据，AI 初判和辅助规则不是人工理由。
            ${ThresholdBasis.GUIDANCE}
            $context
            ${if (compare) "独立比较 current 与两侧，无法可靠区分或动态证据不够时判证据不足。verdict 只能为达标、略低或证据不足。rule 写具体对照理由，representativeFrames 返回空数组。"
            else "先在 observations 中按每条原片的角色分别写出可见神态、视线、造型与姿态配合、构图、动作变化和持续性。优先记录能与近似样例区分的具体细节、出现时段和例外，指出看不清的细节。每条限 300 字，不含用户理由、偏好、达标结论和推断。再在 rule 中按当前审美判断解释动态依据和易混之处。每条推荐零到三个体现差异的已读时刻，写出推荐依据。verdict 填学习。"}
            只返回 JSON，不用 Markdown。rule 最多 512 字。evidence 按每个角色列出至少两个实际读取的不同画面时间点，单位为整数毫秒。
            {${observed}"rule":"判断依据","verdict":"${if (compare) "达标" else "学习"}","evidence":$evidence,"representativeFrames":[{"role":"$first","ms":500,"reason":"依据"}]}
        """.trimIndent()
        val content = buildList<Map<String,String>> {
            files.forEach { (role,id) ->
                add(mapOf("type" to "input_text","text" to "$role · ${titles[role]}"))
                add(mapOf("type" to "input_video_reference","execution" to "server","file_id" to id))
            }
            add(mapOf("type" to "input_text","text" to prompt))
        }
        return gson.toJson(mapOf("model" to MODEL,"store" to false,
            "tools" to listOf(mapOf("type" to "video_read","execution" to "server")),
            "input" to listOf(mapOf("role" to "user","content" to content))))
    }

    suspend fun request(key: String, files: Map<String,String>, durations: Map<String,Long>, context: String,
                usage: (OpenAiUsage) -> Unit): VideoFinding {
        val request = Request.Builder().url("https://api.openai.com/v1/responses")
            .header("Authorization","Bearer $key").post(body(files,context).toRequestBody("application/json".toMediaType())).build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) = continuation.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    try {
                        continuation.resume(response.use { decode(it, files, durations, usage) })
                    } catch (e: Exception) { continuation.resumeWithException(e) }
                }
            })
        }
    }

    private fun decode(response: Response, files: Map<String,String>, durations: Map<String,Long>,
        usage: (OpenAiUsage) -> Unit): VideoFinding {
            if (!response.isSuccessful) throw VideoFailure("OpenAI HTTP ${response.code}，请检查视频模型权限和文件格式")
            val root = JsonParser.parseString(response.body!!.string()).asJsonObject
            usage(OpenAiUsage.parse(MODEL,root))
            return parse(root, files, durations)
    }

    private fun JsonObject.str(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    private fun JsonObject.items(name: String) = get(name)?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonObject }?.asJsonObject }.orEmpty()

    fun parse(root: JsonObject, files: Map<String,String>, durations: Map<String,Long>): VideoFinding {
        if (root.str("status") != "completed") throw VideoFailure("视频读取未完成")
        val output = root.items("output")
        val calls = output.filter { it.str("type") == "video_read_call" && it.str("status") == "completed" }
            .groupBy { it.str("call_id") }
        val times = files.keys.associateWith { sortedSetOf<Long>() }
        output.filter { it.str("type") == "video_read_call_output" && it.str("status") != "failed" }.forEach { part ->
            val call = calls[part.str("call_id").takeIf { it.isNotBlank() } ?: return@forEach]?.singleOrNull() ?: return@forEach
            val file = call.str("file_id").ifEmpty { call.str("video_id") }
            val role = files.entries.singleOrNull { it.value == file }?.key ?: return@forEach
            val result = part.get("output")?.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            for (frame in result.items("frames")) {
                val sec = frame.str("timestamp_seconds").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: continue
                val ms = (sec * 1000).roundToLong()
                if (ms in 0 until durations.getValue(role)) times.getValue(role).add(ms)
            }
        }
        if (times.any { it.value.size < 2 }) throw VideoFailure("缺少可核对的动态画面")
        val text = output.filter { it.str("type") == "message" }.flatMap { it.items("content") }
            .filter { it.str("type") == "output_text" }.joinToString("") { it.str("text") }
        val result = JsonParser.parseString(text.trim().removePrefix("```json").removeSuffix("```")).asJsonObject
        val evidence = times.mapValues { (role, seen) ->
            val cited = result.getAsJsonObject("evidence").getAsJsonArray(role)
                .map { it.asString.toLong() }.distinct()
            val verified = cited.map { ms ->
                if (ms !in 0 until durations.getValue(role)) throw VideoFailure("引用时间越界")
                seen.firstOrNull { abs(it-ms)<=1 } ?: throw VideoFailure("AI 引用的时间不在已读画面中")
            }.distinct()
            if (verified.size < 2) throw VideoFailure("不同的已读时刻不足")
            verified
        }
        val rule = AiAnalysisLogFormatter.redactSecrets(result.str("rule").trim())
        if (rule.isBlank() || rule.codePointCount(0,rule.length) > 512) throw VideoFailure("判断依据缺失或过长")
        val verdict = result.str("verdict")
        val compare = CURRENT in files
        if (if (compare) verdict !in listOf("达标","略低","证据不足") else verdict != "学习") throw VideoFailure("判断格式不正确")
        val raw = if (compare) emptyList() else result.items("representativeFrames")
        val accepted = mutableListOf<VideoMoment>()
        for (item in raw) {
            val role = item.str("role")
            val ms = item.str("ms").toLongOrNull() ?: continue
            val reason = AiAnalysisLogFormatter.redactSecrets(item.str("reason").trim()).take(200)
            if (reason.isEmpty() || role !in times || ms !in 0 until durations.getValue(role)) continue
            val stamp = times.getValue(role).firstOrNull { abs(ms-it)<=1 } ?: continue
            if (accepted.count { it.role == role } < 3 && accepted.none { it.role == role && it.ms == stamp })
                accepted += VideoMoment(role,stamp,reason)
        }
        val observations = if (compare) null else {
            val values = result.get("observations")?.takeIf { it.isJsonObject }?.asJsonObject
            if (values == null || values.keySet() != files.keys) throw VideoFailure("缺少与原片逐条对应的客观观察")
            files.keys.associateWith { role ->
                val rawText = values.get(role)
                if (!rawText.isJsonPrimitive || !rawText.asJsonPrimitive.isString) throw VideoFailure("视频观察格式错误")
                val value = AiAnalysisLogFormatter.redactSecrets(rawText.asString.trim())
                if (value.isBlank() || value.codePointCount(0,value.length) > 300) throw VideoFailure("视频观察为空或过长")
                value
            }
        }
        return VideoFinding(rule,verdict,evidence,accepted,raw.size-accepted.size,OpenAiUsage.parse(MODEL,root),observations)
    }
}
