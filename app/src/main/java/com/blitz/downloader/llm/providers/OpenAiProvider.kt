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
import com.blitz.downloader.llm.WirePart
import com.blitz.downloader.llm.DiagnosticReply
import com.blitz.downloader.llm.OpenAiUsage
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

internal interface OpenAiReferences {
    suspend fun acquire(config: AiConnectionConfig, images: Map<Int, ImagePart>): ReferenceLease
}

internal class ReferenceLease(
    val ids: Map<Int, String> = emptyMap(),
    val invalidate: suspend () -> Unit = {},
    val release: suspend () -> Unit = {},
)

private class IncompatibleInput(val fileError: Boolean) : Exception()

internal fun supportsBreakpoints(model: String) =
    Regex("""gpt-(5\.6|6(?:\.[123])?)(?:-(astra|sol|terra|pro|mini))?(?:-\d{4}-\d{2}-\d{2})?""").matches(model)

internal class OpenAiProvider(
    private val config: AiConnectionConfig,
    private val api: OpenAiResponsesApi = sharedApi,
    private val testApi: OpenAiResponsesApi = sharedTestApi,
    private val files: OpenAiReferences? = null,
) : LlmProvider {
    override val providerId = config.service.id
    override val modelId = config.model

    override suspend fun generateTagSuggestion(request: TagSuggestionRequest): Result<TagSuggestionResponse> = call {
        val sorted = request.copy(thresholds = request.thresholds.sortedBy { if (it.ordinaryTagId>0) it.ordinaryTagId else Long.MAX_VALUE })
        val prompt = TagSuggestionRequestBuilder.openAiText(sorted)
        val wire = mutableListOf<WirePart>()
        val boundaries = mutableSetOf<Int>()
        val references = mutableMapOf<Int, ImagePart>()
        fun text(value: String, end: Boolean = false) {
            if (end) boundaries += wire.size
            wire += WirePart(text = value)
        }
        fun image(part: ImagePart, detail: String, reference: Boolean = false) {
            if (reference) references[wire.size] = part
            wire += WirePart(bytes = part.jpegBytes, detail = detail)
        }
        text(prompt.fixed, end = true)
        if (sorted.thresholds.isNotEmpty()) {
            text(prompt.references)
            sorted.thresholds.forEach { threshold ->
                threshold.labelledFrames().forEach { (label, frame) ->
                    text(label)
                    image(frame, "high", reference = true)
                }
            }
            text("以上为门槛参考图，不属于当前视频证据。", end = true)
        }
        text(prompt.current)
        request.multimodalEvidenceSamples.forEachIndexed { index, sample ->
            text("同作者历史案例 ${index + 1}，仅供参考。文案：${sample.desc}。" +
                "用户采纳：${sample.acceptedTagNames.joinToString("、")}。" +
                "用户拒绝：${sample.rejectedTagNames.joinToString("、")}。")
            sample.evidenceImage?.let { image(it, "low") }
        }
        text("以下是当前视频的图片。evidenceFrames 仅使用下面标注的序号。图片 0（封面）")
        image(request.coverImage, "high")
        request.keyFrames.forEachIndexed { index, frame ->
            text("当前视频图片 ${index + 1}")
            image(frame, if (frame.hasFace) "high" else "low")
        }

        val lease = files?.acquire(config, references) ?: ReferenceLease()
        suspend fun send(compatible: Boolean): Parsed {
            val explicit = !compatible && supportsBreakpoints(modelId)
            val content = wire.mapIndexed { index, part ->
                val id = if (compatible) null else lease.ids[index]
                when {
                    part.text != null && explicit && index in boundaries ->
                        textPart(part.text) + ("prompt_cache_breakpoint" to mapOf("mode" to "explicit"))
                    part.text != null -> textPart(part.text)
                    id != null -> mapOf("type" to "input_image", "file_id" to id, "detail" to part.detail)
                    else -> imagePart(ImagePart(requireNotNull(part.bytes), false), part.detail)
                }
            }
            val trace = request.onNetworkUpdate?.let { LlmNetworkTrace(config.service.displayName, modelId, onUpdate = it) }
            return create(api, listOf(mapOf("role" to "user", "content" to content)), structured = true,
                trace = trace, explicit = explicit, onUsage = request.onOpenAiUsage,
                usingFiles = !compatible && lease.ids.isNotEmpty(),
                schema = GeminiProvider.TAG_SUGGESTION_SCHEMA
                    .let { if (request.focusIds.isEmpty()) it else DiagnosticProtocol.schema(it) }
                    .let { if (sorted.thresholds.isEmpty()) it else BorderlineProtocol.schema(it) }
                    .let { if (sorted.compositeMode==0) it else CompositeProtocol.schema(it) }.toStrictJsonSchema())
        }
        val response = try {
            try {
                send(false)
            } catch (error: IncompatibleInput) {
                if (error.fileError) lease.invalidate()
                send(true)
            }
        } finally {
            lease.release()
        }
        request.capture?.invoke(wire, response.text)
        try {
            gson.fromJson(response.text, GeminiTagSuggestionPayload::class.java)
                .toDomain().copy(diagnostics = response.diagnostics,
                    composite = if(sorted.compositeMode>0) CompositeProtocol.parse(response.text,sorted.compositeMode) else null,
                    borderlineThresholds = if (sorted.thresholds.isEmpty()) emptyList() else BorderlineProtocol.parse(response.text))
        } catch (error: Exception) {
            throw LlmResponseException("OpenAI 标签输出解析失败", response.diagnostics)
        }
    }

    override suspend fun learnPreference(request: PreferenceLearningRequest): Result<PreferenceLearningResponse> = call {
        val referenceImages = request.thresholdImages || request.visualEnhancement
        val refs = if (referenceImages) request.images.mapIndexed { i, pair -> i to pair.second }.toMap() else emptyMap()
        val lease = if (refs.isEmpty()) ReferenceLease() else files?.acquire(config, refs) ?: ReferenceLease()
        suspend fun send(ids: Map<Int,String>): Parsed {
            val content = buildList {
                add(textPart(request.prompt()))
                request.images.forEachIndexed { index, (caseId, image) ->
                    add(textPart(if (referenceImages) caseId else "案例 $caseId 的证据图"))
                    val id = ids[index]
                    if (id == null) add(imagePart(image, if (referenceImages) "high" else "low"))
                    else add(mapOf("type" to "input_image","file_id" to id,"detail" to "high"))
                }
            }
            return create(api,listOf(mapOf("role" to "user","content" to content)),learning=true,
                schema=if (request.contrast) contrastSchema else learningSchema,usingFiles=ids.isNotEmpty())
        }
        val response = try {
            try { send(lease.ids) } catch (e: IncompatibleInput) {
                if (!e.fileError) throw e
                lease.invalidate()
                send(emptyMap())
            }
        } finally { lease.release() }
        PreferenceLearningProtocol.parse(response.text, response.diagnostics, merging = request.merging, request = request)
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

    internal suspend fun diagnose(parts: List<WirePart>, review: Boolean, agent: Boolean, previous: String?): DiagnosticReply {
        require(!review || (!agent && previous == null))
        require(previous == null || agent)
        val content = parts.map { p ->
            p.text?.let(::textPart) ?: imagePart(ImagePart(requireNotNull(p.bytes),false),p.detail)
        }
        val parsed = create(api, listOf(mapOf("role" to "user", "content" to content)),
            schema = if (review) DiagnosticProtocol.schema().toStrictJsonSchema() else null,
            agent = agent, previous = previous)
        return DiagnosticReply(parsed.text,parsed.diagnostics.tokenUsage,parsed.next)
    }

    private suspend fun create(
        api: OpenAiResponsesApi,
        input: Any,
        structured: Boolean = false,
        explicit: Boolean = false,
        usingFiles: Boolean = false,
        onUsage: ((OpenAiUsage) -> Unit)? = null,
        trace: LlmNetworkTrace? = null,
        learning: Boolean = false,
        schemaName: String? = null,
        schema: Map<String, Any>? = null,
        agent: Boolean = false, previous: String? = null,
    ): Parsed {
        val request = buildMap {
            put("model", modelId)
            put("input", input)
            put("store", agent)
            if (explicit) put("prompt_cache_options", mapOf("mode" to "explicit"))
            if (previous != null) put("previous_response_id",previous)
            if (structured || learning || schema != null) {
                put("text", mapOf("format" to mapOf(
                    "type" to "json_schema",
                    "name" to (schemaName ?: if (learning) "preference_learning" else "tag_suggestion"),
                    "strict" to true,
                    "schema" to (schema ?: if (learning) learningSchema else tagSchema),
                )))
            }
        }
        val response = try {
            api.create("Bearer ${config.apiKey}", request, trace)
        } catch (error: IOException) {
            onUsage?.invoke(OpenAiUsage(modelId))
            throw error
        }
        val raw = try {
            (if (response.isSuccessful) response.body() else response.errorBody())?.use { it.string() }.orEmpty()
        } catch (e: IOException) {
            onUsage?.invoke(OpenAiUsage(modelId))
            throw e
        }.replace(config.apiKey, "[REDACTED]")
        val root = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        onUsage?.invoke(OpenAiUsage.parse(modelId, root))
        val diagnostics = LlmResponseDiagnostics(
            rawResponseBody = AiAnalysisLogFormatter.sanitizeResponse(raw),
            tokenUsage = root?.get("usage")?.takeIf { it.isJsonObject }?.toString(),
        )
        fun fail(detail: String, message: String = detail, retryable: Boolean = false): Nothing =
            throw LlmResponseException(message, diagnostics, retryable = retryable, failureDetail = detail)

        if (!response.isSuccessful) {
            val status = response.code()
            val error = root?.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
            val code = error?.string("code")
            val hint = listOf(code, error?.string("param"), error?.string("message")).joinToString(" ").lowercase()
            val fileError = usingFiles && status in setOf(400, 404, 410) &&
                listOf("file_id", "file_not_found", "file-", "invalid_file", "file expired").any { it in hint }
            if (fileError || (explicit && status == 400 && "prompt_cache" in hint)) throw IncompatibleInput(fileError)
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
        return Parsed(text, diagnostics, if (agent) root.string("id") else null)
    }

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.objects(name: String): List<JsonObject> =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { item -> item.isJsonObject }?.asJsonObject }.orEmpty()

    private data class Parsed(val text: String, val diagnostics: LlmResponseDiagnostics, val next: String?)

    companion object {
        private val gson = Gson()
        private val contrastSchema by lazy { PreferenceLearningProtocol.contrastSchema.toStrictJsonSchema() }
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
