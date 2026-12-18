package com.blitz.downloader.llm.providers

import com.blitz.downloader.config.*
import com.blitz.downloader.llm.*
import com.google.gson.*
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Response
import java.io.IOException

class OpenAiCacheTest {
    private fun image(id: Int) = ImagePart(byteArrayOf(id.toByte()), false)
    private val group = TagThresholdSuggestion(2,"蓝色",3,"上","下",image(3),image(4),"稳定门槛")
    private val request = TagSuggestionRequest(image(0),listOf(image(1)),"当前标题",listOf(TagWordEntry(2,"蓝色"), TagWordEntry(3,"夯")),
        existingTags = listOf(TagWordEntry(4,"当前已选")), preferenceProfileText = "选中的规则",
        thresholds = listOf(group), multimodalEvidenceSamples = listOf(MultimodalEvidenceSample("同作者",listOf("蓝色"),evidenceImage=image(2))))
    private val calls = mutableListOf<JsonObject>()
    private var failure = ""
    private var invalid = false
    private var released = 0
    private val api = object : OpenAiResponsesApi {
        override suspend fun create(authorization: String, body: Map<String, Any>, trace: LlmNetworkTrace?): Response<okhttp3.ResponseBody> {
            calls += Gson().toJsonTree(body).asJsonObject
            if (failure == "timeout") throw IOException()
            if (failure.isNotEmpty() && (calls.size == 1 || failure == "repeat")) {
                return Response.error(400, """{"error":{"param":"prompt_cache_options","message":"$failure"}}""".toResponseBody())
            }
            val output = Gson().toJson("""{"visualFeatureProfile":{},"candidates":[]}""")
            return Response.success("""{"status":"completed","usage":{"input_tokens":40,"input_tokens_details":{"cached_tokens":0}},"output":[{"type":"message","content":[{"type":"output_text","text":$output}]}]}""".toResponseBody())
        }
    }
    private val files = object : OpenAiReferences {
        override suspend fun acquire(config: AiConnectionConfig, images: Map<Int, ImagePart>) =
            ReferenceLease(images.keys.associateWith { "file-fixture" }, { invalid = true }, { released++ })
    }
    private fun provider(model: String = "gpt-6-astra", refs: OpenAiReferences? = null) =
        OpenAiProvider(AiConnectionConfig(AiService.OPENAI,"secret",model),api,files=refs)
    private fun parts(i: Int) = calls[i]["input"].asJsonArray[0].asJsonObject["content"].asJsonArray.map { it.asJsonObject }

    @Test fun stablePrefixAndLocalCapture() = runBlocking {
        var wire = emptyList<WirePart>()
        val p = provider(refs=files)
        p.generateTagSuggestion(request.copy(capture={ w,_ -> wire=w })).getOrThrow()
        p.generateTagSuggestion(request.copy(desc="新标题",tagVocabulary=request.tagVocabulary.reversed(),
            existingTags=emptyList(), preferenceProfileText="不同规则")).getOrThrow()
        val end = parts(0).indexOfLast { it.has("prompt_cache_breakpoint") }
        assertEquals(2,parts(0).count { it.has("prompt_cache_breakpoint") })
        val prefix = parts(0).take(end+1)
        assertEquals(prefix,parts(1).take(end+1))
        assertTrue("稳定门槛" in prefix.toString())
        listOf("当前标题","当前已选","选中的规则","同作者").forEach {
            assertFalse(it in prefix.toString())
            assertTrue(it in parts(0).drop(end+1).toString())
        }
        assertEquals(2,prefix.count { it.has("file_id") })
        assertEquals(listOf(3,4,2,0,1),wire.mapNotNull { it.bytes?.first()?.toInt() })
        assertEquals(3,parts(0).count { it.has("image_url") })
        assertFalse(calls[0].has("tools"))
        assertEquals(2,released)
    }

    @Test fun missOrUnsupportedNeverPrewarms() = runBlocking {
        val bare = request.copy(thresholds=emptyList())
        provider().generateTagSuggestion(bare).getOrThrow()
        provider("gpt-4.1").generateTagSuggestion(bare).getOrThrow()
        assertEquals(2,calls.size)
        assertEquals(1,parts(0).count { it.has("prompt_cache_breakpoint") })
        assertFalse(calls[1].toString().contains("prompt_cache"))
    }

    @Test fun badFileFallsBackOnce() = runBlocking {
        failure = "invalid file-fixture"
        val usage = mutableListOf<OpenAiUsage>()
        provider(refs=files).generateTagSuggestion(request.copy(onOpenAiUsage={usage+=it})).getOrThrow()
        assertEquals(2,calls.size)
        assertEquals(2,usage.size)
        assertTrue(invalid)
        assertEquals(1,released)
        assertFalse(calls[1].toString().contains("prompt_cache"))
        assertEquals(5,parts(1).count { it.has("image_url") })
    }

    @Test fun noThirdAttemptAndUnknownNetworkResultNeverResent() = runBlocking {
        failure = "repeat"
        assertTrue(provider().generateTagSuggestion(request).isFailure)
        assertEquals(2,calls.size)
        calls.clear()
        failure = "timeout"
        assertTrue(provider().generateTagSuggestion(request).isFailure)
        assertEquals(1,calls.size)
    }

    @Test fun pricesAndPrivacy() {
        val row = OpenAiUsage("gpt-6-astra",100,20,40,10,"default")
        assertEquals(0.00142,row.dollars!!,0.0000001)
        assertNull(row.copy(write=null).dollars)
        assertNull(row.copy(tier="flex").dollars)
        assertTrue("未知" in OpenAiUsage.summary(listOf(row.copy(input=0, read=0))))
        val entry = AiAnalysisLogEntry("id","a",videoTitle="",openAiUsage=listOf(row,row.copy(input=300,read=180),OpenAiUsage("unknown")))
        val log = AiAnalysisLogFormatter.formatAllEntriesToPlainText(listOf(entry))
        assertTrue("50.0%" in log && "2/3" in log)
        val raw = """{"file_id":"file-abc","message":"file-xyz sk-testing /storage/emulated/0/pic.jpg","image_url":"data:image/jpeg;base64,YWJj"}"""
        val clean = AiAnalysisLogFormatter.sanitizeResponse(raw) + AiAnalysisLogFormatter.formatEntryToPlainText(entry.copy(videoDesc=raw))
        listOf("file-abc","file-xyz","sk-testing","pic.jpg","YWJj").forEach { assertFalse(it in clean) }
    }
}
