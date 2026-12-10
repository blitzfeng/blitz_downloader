package com.blitz.downloader.llm.providers

import com.blitz.downloader.config.AiConnectionConfig
import com.blitz.downloader.llm.AiAnalysisLogFormatter
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.LlmProvider
import com.blitz.downloader.llm.LlmNetworkTrace
import com.blitz.downloader.llm.LlmNetworkEvents
import com.blitz.downloader.llm.LlmResponseDiagnostics
import com.blitz.downloader.llm.LlmResponseException
import com.blitz.downloader.llm.PreferenceSummaryRequest
import com.blitz.downloader.llm.PreferenceLearningRequest
import com.blitz.downloader.llm.PreferenceLearningProtocol
import com.blitz.downloader.llm.PreferenceLearningResponse
import com.blitz.downloader.llm.TagSuggestionRequest
import com.blitz.downloader.llm.TagSuggestionRequestBuilder
import com.blitz.downloader.llm.TagSuggestionResponse
import com.blitz.downloader.llm.TagThresholdProtocol
import com.blitz.downloader.llm.TagThresholdRequest
import com.blitz.downloader.llm.isRetryableLlmStatus
import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.model.ThresholdFinding
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.ByteString.Companion.toByteString
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Tag

internal interface OpenAiResponsesApi {
    @POST("v1/responses")
    suspend fun create(
        @Header("Authorization") authorization: String,
        @Body body: Map<String, @JvmSuppressWildcards Any>,
        @Tag trace: LlmNetworkTrace? = null,
    ): Response<ResponseBody>
}

internal class OpenAiProvider(
    private val config: AiConnectionConfig,
    private val api: OpenAiResponsesApi = sharedApi,
    private val testApi: OpenAiResponsesApi = sharedTestApi,
) : LlmProvider {
    override val providerId = config.service.id
    override val modelId = config.model

    override suspend fun generateTagSuggestion(request: TagSuggestionRequest): Result<TagSuggestionResponse> = call {
        val content = buildList {
            add(textPart(TagSuggestionRequestBuilder.buildTagSuggestionPrompt(request)))
            request.multimodalEvidenceSamples.forEachIndexed { index, sample ->
                add(textPart(
                    "同作者历史案例 ${index + 1}，仅供参考。文案：${sample.desc}。" +
                        "用户采纳：${sample.acceptedTagNames.joinToString("、")}。" +
                        "用户拒绝：${sample.rejectedTagNames.joinToString("、")}。",
                ))
                sample.evidenceImage?.let { add(imagePart(it, "low")) }
            }
            request.thresholds.forEach { threshold ->
                add(textPart(threshold.referenceLabel(ThresholdComparison.UPPER_LABEL)))
                add(imagePart(threshold.upperFrame, "high"))
                add(textPart(threshold.referenceLabel(ThresholdComparison.LOWER_LABEL)))
                add(imagePart(threshold.lowerFrame, "high"))
                threshold.supplements.forEach { sample ->
                    add(textPart(threshold.referenceLabel(sample.label)))
                    add(imagePart(sample.frame, "high"))
                }
            }
            add(textPart("以下是当前视频的图片。evidenceFrames 仅使用下面标注的序号。图片 0（封面）"))
            add(imagePart(request.coverImage, "high"))
            request.keyFrames.forEachIndexed { index, frame ->
                add(textPart("当前视频图片 ${index + 1}"))
                add(imagePart(frame, if (frame.hasFace) "high" else "low"))
            }
        }
        val trace = request.onNetworkUpdate?.let { LlmNetworkTrace(config.service.displayName, modelId, onUpdate = it) }
        val response = create(api, listOf(mapOf("role" to "user", "content" to content)), structured = true, trace = trace)
        try {
            gson.fromJson(response.text, GeminiTagSuggestionPayload::class.java)
                .toDomain().copy(diagnostics = response.diagnostics)
        } catch (error: Exception) {
            throw LlmResponseException("OpenAI 标签输出解析失败", response.diagnostics)
        }
    }

    override suspend fun learnPreference(request: PreferenceLearningRequest): Result<PreferenceLearningResponse> = call {
        val content = buildList {
            add(textPart(request.prompt()))
            request.images.forEach { (caseId, image) ->
                add(textPart("案例 $caseId 的证据图"))
                add(imagePart(image, "low"))
            }
        }
        val response = create(api, listOf(mapOf("role" to "user", "content" to content)), learning = true)
        PreferenceLearningProtocol.parse(response.text, response.diagnostics, merging = request.merging)
    }

    override suspend fun summarizePreference(request: PreferenceSummaryRequest): Result<String> = call {
        val prompt = buildString {
            appendLine("根据用户确认的视频标签，用简洁中文总结用户的打标签偏好和判断标准。只输出摘要。")
            request.recentSamples.forEach { sample ->
                appendLine("- 文案：${sample.desc}。最终标签：${sample.confirmedTagNames.joinToString("、")}")
            }
        }
        create(api, prompt).text.trim()
    }

    override suspend fun testConnection(): Result<String> = call {
        create(testApi, "请只回复 OK，用于测试连接。")
        "连接成功（OpenAI · $modelId）"
    }

    suspend fun compareThreshold(request: TagThresholdRequest): Result<List<ThresholdFinding>> = call {
        val content = buildList {
            add(textPart(request.prompt()))
            request.images.forEach { (code, images) ->
                images.forEachIndexed { index, image ->
                    add(textPart("${ThresholdComparison.imageLabel(code)} · 第 ${index + 1} 帧"))
                    add(imagePart(image, "high"))
                }
            }
        }
        val response = create(
            api, listOf(mapOf("role" to "user", "content" to content)),
            schemaName = "tag_threshold_review", schema = TagThresholdProtocol.schema,
        )
        try {
            TagThresholdProtocol.parse(response.text, request)
        } catch (error: Exception) {
            throw LlmResponseException("OpenAI 门槛比较结果无效", response.diagnostics)
        }
    }

    private suspend fun <T> call(block: suspend () -> T): Result<T> {
        config.validationError?.let { return Result.failure(IllegalStateException(it)) }
        return try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: LlmResponseException) {
            Result.failure(error)
        } catch (error: IOException) {
            Result.failure(IOException("OpenAI 网络请求失败：${error.javaClass.simpleName}"))
        } catch (error: Exception) {
            Result.failure(IllegalStateException("OpenAI 请求失败：${error.javaClass.simpleName}"))
        }
    }

    private suspend fun create(
        api: OpenAiResponsesApi,
        input: Any,
        structured: Boolean = false,
        trace: LlmNetworkTrace? = null,
        learning: Boolean = false,
        schemaName: String? = null,
        schema: Map<String, Any>? = null,
    ): Parsed {
        val request = buildMap {
            put("model", modelId)
            put("input", input)
            put("store", false)
            if (structured || learning || schema != null) {
                put("text", mapOf("format" to mapOf(
                    "type" to "json_schema",
                    "name" to (schemaName ?: if (learning) "preference_learning" else "tag_suggestion"),
                    "strict" to true,
                    "schema" to (schema ?: if (learning) learningSchema else tagSchema),
                )))
            }
        }
        val response = api.create("Bearer ${config.apiKey}", request, trace)
        val raw = (if (response.isSuccessful) response.body() else response.errorBody())
            ?.use { it.string() }.orEmpty()
            .replace(config.apiKey, "[REDACTED]")
        val root = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        val diagnostics = LlmResponseDiagnostics(
            rawResponseBody = AiAnalysisLogFormatter.sanitizeResponse(raw),
            tokenUsage = root?.get("usage")?.takeIf { it.isJsonObject }?.toString(),
        )
        fun fail(detail: String, message: String = detail, retryable: Boolean = false): Nothing =
            throw LlmResponseException(message, diagnostics, retryable = retryable, failureDetail = detail)

        if (!response.isSuccessful) {
            val status = response.code()
            val code = root?.get("error")?.takeIf { it.isJsonObject }?.asJsonObject?.string("code")
            val reason = when (code) {
                "insufficient_quota" -> "OpenAI API 额度不足"
                "rate_limit_exceeded" -> "OpenAI 请求触发限流"
                "model_not_found" -> "OpenAI 模型不可用或当前项目无权访问"
                else -> when (status) {
                    400 -> "OpenAI 不接受本次请求的参数或格式"
                    401 -> "OpenAI 鉴权失败"
                    403 -> "OpenAI 拒绝当前项目访问"
                    else -> "OpenAI 请求失败"
                }
            }
            fail("$reason（HTTP $status）", "OpenAI HTTP $status：${diagnostics.rawResponseBody}",
                retryable = isRetryableLlmStatus(status))
        }
        if (root == null) fail("OpenAI 响应 JSON 解析失败")
        if (root.string("status") != "completed") {
            val reason = root.get("incomplete_details")?.takeIf { it.isJsonObject }?.asJsonObject?.string("reason")
            val detail = when (reason) {
                "max_output_tokens" -> "OpenAI 输出达到 token 上限，未完成生成"
                "content_filter" -> "OpenAI 内容策略拦截，未完成生成"
                else -> "OpenAI 未完成生成"
            }
            fail(detail, "OpenAI 未完成生成（${reason ?: root.string("status").orEmpty()}）")
        }
        val content = root.objects("output").filter { it.string("type") == "message" }
            .flatMap { it.objects("content") }
        if (content.any { it.string("type") == "refusal" }) fail("OpenAI 拒绝了本次请求")
        val text = content.filter { it.string("type") == "output_text" }
            .mapNotNull { it.string("text") }.joinToString("")
        if (text.isBlank()) fail("OpenAI 返回结果为空")
        return Parsed(text, diagnostics)
    }

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.objects(name: String): List<JsonObject> =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { item -> item.isJsonObject }?.asJsonObject }.orEmpty()

    private data class Parsed(val text: String, val diagnostics: LlmResponseDiagnostics)

    companion object {
        private val gson = Gson()
        private val learningSchema by lazy { PreferenceLearningProtocol.schema.toStrictJsonSchema() }
        private val tagSchema by lazy { GeminiProvider.TAG_SUGGESTION_SCHEMA.toStrictJsonSchema() }
        private val sharedApi by lazy { createApi(90) }
        private val sharedTestApi by lazy { createApi(20) }

        private fun createApi(seconds: Long): OpenAiResponsesApi = Retrofit.Builder()
            .baseUrl("https://api.openai.com/")
            .client(OkHttpClient.Builder()
                .callTimeout(seconds, TimeUnit.SECONDS)
                .readTimeout(seconds, TimeUnit.SECONDS)
                .writeTimeout(seconds, TimeUnit.SECONDS)
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .eventListenerFactory(LlmNetworkEvents)
                .build())
            .addConverterFactory(GsonConverterFactory.create(gson))
            .build().create(OpenAiResponsesApi::class.java)

        private fun textPart(text: String) = mapOf("type" to "input_text", "text" to text)

        private fun imagePart(image: ImagePart, detail: String) = mapOf(
            "type" to "input_image",
            "detail" to detail,
            "image_url" to "data:image/jpeg;base64,${image.jpegBytes.toByteString().base64()}",
        )

        private fun GeminiSchema.toStrictJsonSchema(): Map<String, Any> = buildMap {
            put("type", type.lowercase())
            properties?.let { fields ->
                put("properties", fields.mapValues { (_, schema) -> schema.toStrictJsonSchema() })
                put("required", fields.keys.toList())
                put("additionalProperties", false)
            }
            items?.let { put("items", it.toStrictJsonSchema()) }
            enumValues?.let { put("enum", it) }
            description?.let { put("description", it) }
        }
    }
}
