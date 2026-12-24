package com.blitz.downloader.llm.providers

import com.blitz.downloader.config.AiConnectionConfig
import com.blitz.downloader.config.AiService
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.LlmResponseException
import com.blitz.downloader.llm.MultimodalEvidenceSample
import com.blitz.downloader.llm.PreferenceLearningRequest
import com.blitz.downloader.llm.TagSuggestionRequest
import com.blitz.downloader.llm.TagThresholdRequest
import com.blitz.downloader.llm.TagThresholdReferenceFrame
import com.blitz.downloader.llm.TagThresholdSuggestion
import com.blitz.downloader.llm.TagChangeSuggestions
import com.blitz.downloader.data.SuggestedTagCodec
import com.blitz.downloader.llm.TagWordEntry
import com.blitz.downloader.llm.requestInPriorityOrder
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class OpenAiProviderTest {
    private class Fixture(code: Int, responseBody: String, files: OpenAiReferences? = null) {
        val requests = mutableListOf<Request>()
        val bodies = mutableListOf<String>()
        private val api = Retrofit.Builder().baseUrl("https://api.openai.com/")
            .client(OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                requests += request
                bodies += Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                    .message("test").body(responseBody.toResponseBody()).build()
            }.build()).addConverterFactory(GsonConverterFactory.create()).build()
            .create(OpenAiResponsesApi::class.java)
        val provider = OpenAiProvider(AiConnectionConfig(AiService.OPENAI, KEY), api, api, files)
    }

    @Test fun analysisSendsImagesAndStrictSchemaAndReadsMessageAfterReasoning() = runBlocking {
        val payload = """{"visualFeatureProfile":{"face":{"visibility":"none"}},"candidates":[{"tagId":12,"tagName":"舞蹈","confidence":0.8,"evidenceFrames":[1],"action":"replace","replacesTagIds":[11],"changeReason":"画面依据"}]}"""
        val fixture = Fixture(200, completed(Gson().toJson(payload)))
        val image = ImagePart(byteArrayOf(1, 2, 3), hasFace = false)
        val result = fixture.provider.generateTagSuggestion(
            TagSuggestionRequest(
                coverImage = image, keyFrames = listOf(image), desc = "新视频",
                tagVocabulary = listOf(TagWordEntry(12, "舞蹈")),
                multimodalEvidenceSamples = listOf(MultimodalEvidenceSample("已审核视频", listOf("舞蹈"), evidenceImage = image)),
            ),
        ).getOrThrow()

        val http = fixture.requests.single()
        assertEquals("/v1/responses", http.url.encodedPath)
        assertEquals("Bearer $KEY", http.header("Authorization"))
        assertFalse(fixture.bodies.single().contains(KEY))
        val body = JsonParser.parseString(fixture.bodies.single()).asJsonObject
        assertEquals("gpt-6-astra", body["model"].asString)
        assertFalse(body["store"].asBoolean)
        val parts = body["input"].asJsonArray[0].asJsonObject["content"].asJsonArray.map { it.asJsonObject }
        val images = parts.filter { it["type"].asString == "input_image" }
        assertEquals(listOf("low", "high", "low"), images.map { it["detail"].asString })
        assertEquals("data:image/jpeg;base64,AQID", images.first()["image_url"].asString)
        assertTrue(parts.any { it["text"]?.asString?.contains("已审核视频") == true })
        val format = body["text"].asJsonObject["format"].asJsonObject
        assertTrue(format["strict"].asBoolean)
        val schema = format["schema"].asJsonObject
        assertFalse(schema["additionalProperties"].asBoolean)
        val candidate = schema["properties"].asJsonObject["candidates"].asJsonObject["items"].asJsonObject
        assertEquals(candidate["properties"].asJsonObject.keySet(), candidate["required"].asJsonArray.map { it.asString }.toSet())
        assertEquals(12L, result.candidates.single().tagId)
        assertEquals(listOf(1), result.candidates.single().evidenceFrames)
        assertEquals("replace", result.candidates.single().action)
        assertEquals(listOf(11L), result.candidates.single().replacesTagIds)
        assertEquals("画面依据", result.candidates.single().changeReason)
    }

    @Test fun thresholdLabelsEveryImageAndMapsBothReferencesInReasons() = runBlocking {
        val output = """{"items":[{"code":"01","status":"below_threshold","reason":"面容弱于upper，贴近 lower 样例。","frames":[1],"upperFrames":[1],"lowerFrames":[1]}]}"""
        val fixture = Fixture(200, completed(Gson().toJson(output)))
        val image = listOf(ImagePart(byteArrayOf(1, 2, 3), hasFace = false))
        val request = TagThresholdRequest("纯欲", "清纯和轻微性感的反差", "反差刚够",
            "面容弱于刚达标样例，露肤更多是加分", linkedMapOf("upper" to image, "lower" to image, "01" to image))

        val finding = fixture.provider.compareThreshold(request).getOrThrow().single()
        val body = JsonParser.parseString(fixture.bodies.single()).asJsonObject
        val content = body["input"].asJsonArray[0].asJsonObject["content"].asJsonArray
        val texts = content.mapNotNull { it.asJsonObject["text"]?.asString }
        assertEquals(listOf("刚达标样例 · 第 1 帧", "略低样例 · 第 1 帧", "候选 01 · 第 1 帧"), texts.drop(1))
        assertTrue(texts.first().contains("「刚达标样例」代表最低可接受水准"))
        assertTrue(texts.first().contains("面容弱于刚达标样例，露肤更多是加分"))
        assertTrue(texts.first().contains("露肤程度只作为辅助加分"))
        assertFalse(request.copy(tagName = "酷飒").prompt().contains("清纯神态"))
        assertEquals("面容弱于刚达标样例，贴近 略低样例。", finding.reason)
    }

    @Test fun ordinaryAnalysisCarriesThresholdAndSupplementFramesWithOneAttributedSuggestion() = runBlocking {
        val output = """{"visualFeatureProfile":{},"candidates":[{"tagId":10,"tagName":"优雅","confidence":0.9,"evidenceFrames":[0]},{"tagId":8,"tagName":"夯","confidence":0.8,"evidenceFrames":[0],"action":"add","changeReason":"举止从容，达到刚达标样例","thresholdTagId":10}]}"""
        val fixture = Fixture(200, completed(Gson().toJson(output)))
        fun frame(id: Byte) = ImagePart(byteArrayOf(id), true)
        val request = TagSuggestionRequest(
            frame(8), emptyList(), "", listOf(TagWordEntry(7, "纯欲"), TagWordEntry(8, "夯"),
                TagWordEntry(9, "甜妹"), TagWordEntry(10, "优雅")),
            thresholds = listOf(
                TagThresholdSuggestion(7, "纯欲", 8, "纯欲最低理由", "纯欲略低理由", frame(1), frame(2), "纯欲启用规则",
                    listOf(TagThresholdReferenceFrame("略低样例（补充 1）", "出现太短", frame(3)))),
                TagThresholdSuggestion(9, "甜妹", 8, "甜妹最低理由", "甜妹略低理由", frame(4), frame(5), "甜妹启用规则"),
                TagThresholdSuggestion(10, "优雅", 8, "举止从容", "姿势略显僵硬", frame(6), frame(7), "优雅启用规则"),
            ),
            commonThresholdRules = "需要清晰的证据",
        )
        val result = fixture.provider.generateTagSuggestion(request).getOrThrow()
        assertEquals(1, fixture.requests.size)
        val body = JsonParser.parseString(fixture.bodies.single()).asJsonObject
        val content = body["input"].asJsonArray[0].asJsonObject["content"].asJsonArray.map { it.asJsonObject }
        val prompt = content[1]["text"].asString
        val pure = prompt.substringAfter("【纯欲 × 夯】").substringBefore("【甜妹 × 夯】")
        val sweet = prompt.substringAfter("【甜妹 × 夯】").substringBefore("【优雅 × 夯】")
        val elegant = prompt.substringAfter("【优雅 × 夯】")
        assertTrue(pure.contains("纯欲启用规则") && pure.contains("出现太短") && pure.contains("清纯神态"))
        assertTrue(sweet.contains("甜妹启用规则"))
        assertFalse(sweet.contains("清纯神态"))
        assertTrue(elegant.contains("优雅启用规则") && content.first()["text"].asString.contains("需要清晰的证据"))
        assertFalse(elegant.contains("甜妹启用规则"))
        assertEquals(listOf("纯欲 × 夯 · 刚达标样例", "纯欲 × 夯 · 略低样例", "纯欲 × 夯 · 略低样例（补充 1）",
            "甜妹 × 夯 · 刚达标样例", "甜妹 × 夯 · 略低样例", "优雅 × 夯 · 刚达标样例", "优雅 × 夯 · 略低样例"),
            listOf(2, 4, 6, 8, 10, 12, 14).map { content[it]["text"].asString })
        assertEquals(listOf("AQ==", "Ag==", "Aw==", "BA==", "BQ==", "Bg==", "Bw==", "CA==").map { "data:image/jpeg;base64,$it" },
            content.mapNotNull { it["image_url"]?.asString })
        val candidates = TagChangeSuggestions.checkThreshold(result.candidates, request, emptySet())
        assertEquals(listOf(10L, 8L), candidates.map { it.tagId })
        assertEquals(10L, SuggestedTagCodec.decode(SuggestedTagCodec.encode(candidates)).getValue(8).thresholdTagId)
        assertTrue(TagChangeSuggestions.checkThreshold(result.candidates.drop(1), request, emptySet()).isEmpty())
        assertEquals(listOf(10L), TagChangeSuggestions.checkThreshold(
            result.candidates, request.copy(thresholds = request.thresholds.dropLast(1)), emptySet(),
        ).map { it.tagId })
        assertEquals(listOf(10L), TagChangeSuggestions.checkThreshold(
            listOf(candidates.first(), candidates.last().copy(evidenceFrames = listOf(2))), request, emptySet(),
        ).map { it.tagId })
    }

    @Test fun learningUsesStrictSchemaAndLowResolution() = runBlocking {
        val payload = """{"rules":[{"scope":"tag","tagIds":[12],"criteria":"标准","positiveSignals":[],"negativeSignals":["反例"],"replacementConditions":[],"coexistenceConditions":[],"sourceNodeIds":["node"],"representativeCaseIds":["a"],"insufficientEvidence":true}]}"""
        val fixture = Fixture(200, completed(Gson().toJson(payload)))
        val result = fixture.provider.learnPreference(com.blitz.downloader.llm.PreferenceLearningRequest(
            "计划", listOf("a" to ImagePart(byteArrayOf(1, 2, 3), false)),
        )).getOrThrow()
        assertEquals("tag:12", result.rules.single().scopeKey)
        assertEquals(listOf("反例"), result.rules.single().negativeSignals)
        val body = JsonParser.parseString(fixture.bodies.single()).asJsonObject
        assertEquals("preference_learning", body.getAsJsonObject("text").getAsJsonObject("format")["name"].asString)
        assertTrue(fixture.bodies.single().contains("\"detail\":\"low\""))
        assertEquals("Bearer $KEY", fixture.requests.single().header("Authorization"))
    }

    @Test fun pictureAndVisualReExtractionCanUseExistingThresholdFiles() = runBlocking {
        var leases = 0
        val files = object : OpenAiReferences {
            override suspend fun acquire(config: AiConnectionConfig, images: Map<Int, ImagePart>): ReferenceLease {
                assertEquals(setOf(0),images.keys)
                leases++
                return ReferenceLease(mapOf(0 to "file-frame"),release={ leases-- })
            }
        }
        val f = Fixture(200,completed(Gson().toJson("""{"rules":[]}""")),files)
        val request = PreferenceLearningRequest("门槛",listOf("样例" to ImagePart(byteArrayOf(1),false)),thresholdImages=true)
        f.provider.learnPreference(request).getOrThrow()
        assertTrue(f.bodies.single().contains("file-frame"))
        assertFalse(f.bodies.single().contains("data:image"))
        assertEquals(0,leases)
        val enhanced = request.copy(thresholdImages=false,videoSynthesis=true,merging=true)
        f.provider.learnPreference(enhanced).getOrThrow()
        assertTrue(f.bodies.last().contains("file-frame"))
        assertTrue(f.bodies.last().contains("\"detail\":\"high\""))
        assertTrue(f.bodies.last().contains("\"inferences\""))
        assertEquals(0,leases)
        f.provider.learnPreference(enhanced.copy(images=emptyList())).getOrThrow()
        assertFalse(f.bodies.last().contains("input_image"))
        f.provider.learnPreference(request.copy(thresholdImages=false,historyOnly=true)).getOrThrow()
        assertFalse(f.bodies.last().contains("\"inferences\""))
        assertFalse(f.bodies.last().contains("file-frame"))
    }

    @Test fun rateLimitSelectsNextProvider() = runBlocking {
        val limited = Fixture(429, """{"error":{"message":"额度用尽"}}""")
        val available = Fixture(200, completed("\"OK\""))
        val (provider, _) = listOf(limited.provider, available.provider)
            .requestInPriorityOrder { it.testConnection() }.getOrThrow()
        assertSame(available.provider, provider)
        assertEquals(1, limited.requests.size)
        assertEquals(1, available.requests.size)
    }

    @Test fun learningFailureDetailsDistinguishApiErrorsAndIncompleteResponses() = runBlocking {
        val examples = listOf(
            Fixture(400, """{"error":{"message":"私人响应 $KEY"}}""") to "OpenAI 不接受本次请求的参数或格式（HTTP 400）",
            Fixture(429, """{"error":{"code":"insufficient_quota"}}""") to "OpenAI API 额度不足（HTTP 429）",
            Fixture(200, """{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}""")
                to "OpenAI 输出达到 token 上限，未完成生成",
            Fixture(200, """{"status":"incomplete","incomplete_details":{"reason":"content_filter"}}""")
                to "OpenAI 内容策略拦截，未完成生成",
            Fixture(200, """{"status":"incomplete","incomplete_details":{"reason":"私人响应"}}""")
                to "OpenAI 未完成生成",
            Fixture(200, """{"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":"私人响应"}]}]}""")
                to "OpenAI 拒绝了本次请求",
        )
        for ((fixture, expected) in examples) {
            val failure = fixture.provider.learnPreference(PreferenceLearningRequest("合成规则", merging = true))
                .exceptionOrNull() as LlmResponseException
            assertEquals(expected, failure.failureDetail)
        }
    }

    @Test fun learningKeepsEveryMergeReferenceForSourceValidation() = runBlocking {
        val cases = (1..9).map { "case-$it" }
        val payload = """{"rules":[{"scope":"tag","tagIds":[12],"criteria":"标准","positiveSignals":[],
            "negativeSignals":[],"replacementConditions":[],"coexistenceConditions":[],"sourceNodeIds":["node"],
            "representativeCaseIds":${Gson().toJson(cases)},"insufficientEvidence":true}]}"""
        val fixture = Fixture(200, completed(Gson().toJson(payload)))
        val response = fixture.provider.learnPreference(PreferenceLearningRequest("子节点", merging = true)).getOrThrow()
        assertEquals(cases, response.rules.single().representativeCaseIds)
        assertTrue(fixture.bodies.single().contains("最多保留 8 个"))

        val extraction = fixture.provider.learnPreference(PreferenceLearningRequest("叶子节点"))
        assertEquals("模型返回的代表案例数超过上限", (extraction.exceptionOrNull() as LlmResponseException).failureDetail)
    }

    @Test fun providerRefusalDoesNotSendToNextProvider() = runBlocking {
        val refused = Fixture(200, """
            {"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":"拒绝"}]}]}
        """.trimIndent())
        val available = Fixture(200, completed("\"OK\""))
        val result = listOf(refused.provider, available.provider).requestInPriorityOrder { it.testConnection() }
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("拒绝"))
        assertTrue(available.requests.isEmpty())
    }

    @Test fun authenticationErrorDoesNotFallbackOrExposeKey() = runBlocking {
        val unauthorized = Fixture(401, """{"error":{"message":"Invalid key $KEY"}}""")
        val available = Fixture(200, completed("\"OK\""))
        val failure = listOf(unauthorized.provider, available.provider)
            .requestInPriorityOrder { it.testConnection() }.exceptionOrNull()!!
        assertTrue(failure.message.orEmpty().contains("401"))
        assertFalse(failure.message.orEmpty().contains(KEY))
        assertTrue(available.requests.isEmpty())
    }

    @Test fun priorityPreservesLegacyAndNormalizesSavedOrder() {
        assertEquals(listOf(AiService.VERTEX_AI, AiService.GEMINI, AiService.OPENAI), AiService.priority(null, "vertex_ai"))
        assertEquals(listOf(AiService.OPENAI, AiService.GEMINI, AiService.VERTEX_AI), AiService.priority("openai,openai,unknown", null))
    }

    companion object {
        private const val KEY = "sk-test-only"

        private fun completed(textJson: String) = """
            {"status":"completed","output":[{"type":"reasoning"},{"type":"message","content":[{"type":"output_text","text":$textJson}]}]}
        """.trimIndent()
    }
}
