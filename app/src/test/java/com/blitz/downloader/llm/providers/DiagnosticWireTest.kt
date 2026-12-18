package com.blitz.downloader.llm.providers

import com.blitz.downloader.config.*
import com.blitz.downloader.llm.*
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class DiagnosticWireTest {
    private val bodies = mutableListOf<String>()
    private var failFirst = false
    private val payload = """{"visualFeatureProfile":{"face":{"visibility":"none"}},"candidates":[],"judgments":[{"broken":true}]}"""
    private val retrofit = Retrofit.Builder().baseUrl("https://example.invalid/").client(
        OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            bodies += Buffer().also { r.body!!.writeTo(it) }.readUtf8()
            val json = Gson().toJson(payload)
            val body = if (r.url.host == "example.invalid")
                """{"status":"completed","id":"resp_fixture","usage":{"input_tokens":9},"output":[{"type":"message","content":[{"type":"output_text","text":$json}]}]}"""
                else """{"candidates":[{"content":{"parts":[{"text":$json}]},"finishReason":"STOP"}]}"""
            val status = if (failFirst && bodies.size == 1) 503 else 200
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(status).message("fixture").body(body.toResponseBody()).build()
        }.build()).addConverterFactory(GsonConverterFactory.create()).build()
    private val open = OpenAiProvider(AiConnectionConfig(AiService.OPENAI,"test-secret"),retrofit.create(OpenAiResponsesApi::class.java))

    @Test fun threeServicesCaptureFinalImagesAndFocusDoesNotAddCalls() = runBlocking {
        for (type in AiService.entries) {
            val provider: LlmProvider = if (type == AiService.OPENAI) open else
                GeminiProvider(AiConnectionConfig(type,"fixture"),retrofit.create(GeminiApiService::class.java))
            fun img(n: Int) = ImagePart(byteArrayOf(n.toByte()),false)
            var wire = emptyList<WirePart>()
            val req = TagSuggestionRequest(img(0),listOf(img(1)),"test",listOf(TagWordEntry(1,"蓝")),
                multimodalEvidenceSamples=listOf(MultimodalEvidenceSample("history",listOf("蓝"),evidenceImage=img(2))),
                thresholds=listOf(TagThresholdSuggestion(1,"蓝",3,"上","下",img(3),img(4))),
                capture = { parts,_ -> wire = parts })
            bodies.clear()
            provider.generateTagSuggestion(req).getOrThrow()
            assertFalse(bodies.single().contains("judgments"))
            assertTrue(provider.generateTagSuggestion(req.copy(focusIds=listOf(1L))).getOrThrow().candidates.isEmpty())
            assertEquals(2,bodies.size)
            assertTrue(bodies.last().contains("judgments"))
            val images = wire.filter { it.bytes != null }
            assertEquals(if (type == AiService.OPENAI) listOf(3,4,2,0,1) else listOf(2,3,4,0,1),images.map { it.bytes!!.single().toInt() })
            assertEquals(if (type == AiService.OPENAI) listOf("high","high","low","high","low")
                else listOf("LOW","MEDIUM","MEDIUM","MEDIUM","LOW").map { "MEDIA_RESOLUTION_$it" },images.map { it.detail })
        }
    }

    @Test fun onlyAgentCanStoreAndContinue() = runBlocking {
        val first = open.diagnose(listOf(WirePart("first")),false,true,null)
        assertTrue(first.usage!!.contains("9"))
        assertEquals("resp_fixture",first.next)
        open.diagnose(listOf(WirePart("next")),false,true,first.next)
        open.diagnose(listOf(WirePart("neutral")),true,false,null)
        open.diagnose(listOf(WirePart("local")),false,false,null)
        val requests = bodies.map { JsonParser.parseString(it).asJsonObject }
        assertEquals(listOf(true,true,false,false),requests.map { it["store"].asBoolean })
        assertEquals(listOf(false,true,false,false),requests.map { it.has("previous_response_id") })
        assertFalse("first" in bodies[1])
        assertTrue(runCatching { open.diagnose(listOf(WirePart("bad")),true,true,first.next) }.isFailure)
        assertEquals(4,bodies.size)
    }

    @Test fun fallbackCapturesOnlySuccessfulModelAndGoogleChatHasNoCloudChain() = runBlocking {
        val google = listOf(AiService.GEMINI,AiService.VERTEX_AI).map {
            GeminiProvider(AiConnectionConfig(it,"test-secret"),retrofit.create(GeminiApiService::class.java))
        }
        val captures = mutableListOf<List<WirePart>>()
        val req = TagSuggestionRequest(ImagePart(byteArrayOf(1),false),emptyList(),"video",
            listOf(TagWordEntry(1,"蓝")),capture = { parts,_ -> captures += parts })
        failFirst = true
        val success = listOf<LlmProvider>(open,google.first()).requestInPriorityOrder {
            it.generateTagSuggestion(req)
        }.getOrThrow()
        assertEquals("gemini",success.first.providerId)
        assertEquals(google.first().modelId,success.first.modelId)
        assertEquals("MEDIA_RESOLUTION_MEDIUM",captures.single().last().detail)
        assertEquals(2,bodies.size)
        google.forEach { provider ->
            provider.diagnose(listOf(WirePart("selected-only")),false)
            assertTrue("selected-only" in bodies.last())
            assertFalse("previous_response_id" in bodies.last() || "video" in bodies.last())
        }
    }
}
