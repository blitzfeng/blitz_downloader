package com.blitz.downloader.llm.providers

import com.blitz.downloader.data.OpenAiThresholdFrames
import com.blitz.downloader.data.FramePickRecord
import com.blitz.downloader.llm.*
import com.google.gson.*
import org.junit.Assert.*
import org.junit.Test

class ThresholdVideoTest {
    private val pair = mapOf("upper" to "file-U","lower" to "file-L")
    private val trio = pair + ("current" to "file-C")
    private val gson = Gson()
    private fun result(files: Map<String,String> = pair, invalid: String = "", rows: List<VideoMoment> = emptyList()): VideoFinding {
        val evidence = files.keys.associateWith { listOf(10L,400L) }
        val message = mapOf("verdict" to if ("current" !in files) "学习" else "达标","rule" to "观察动作持续时间",
            "observations" to if (invalid == "missing") emptyMap() else files.keys.associateWith { "画面中有转身动作" },
            "evidence" to if (invalid=="repeat") evidence+("upper" to listOf(9L,11L)) else evidence,"representativeFrames" to rows)
        val parts = files.entries.flatMap { (role,file) ->
            val times=if (invalid=="audio") emptyList() else listOf(0.010,0.400,0.600,0.800,0.900)
            listOf(mapOf("type" to "video_read_call","status" to "completed","call_id" to role,
                "file_id" to if (invalid=="file") "file-unknown" else file),
                mapOf("type" to "video_read_call_output","call_id" to if (invalid=="call") "missing" else role,
                    "output" to mapOf("frames" to times.map { mapOf("timestamp_seconds" to it) })))
        } + mapOf("type" to "message","content" to listOf(mapOf("type" to "output_text","text" to gson.toJson(message))))
        val body = gson.toJsonTree(mapOf("status" to "completed","output" to parts)).asJsonObject
        return ThresholdVideoProtocol.parse(body,files,files.keys.associateWith { 1000L })
    }

    @Test fun separatesObservedDetailsFromTheOriginalJudgment() {
        assertEquals(pair.keys,result().observations!!.keys)
        assertNull(result(trio).observations)
        assertThrows(VideoFailure::class.java) { result(invalid="missing") }
    }

    @Test fun singleSelectionNeverLeaksAnotherClipOrReason() {
        val main = com.blitz.downloader.data.Clip("u","不应外发的主理由",8,"u",900)
        val pair = com.blitz.downloader.data.VideoPair(1,"舞蹈",2,"定义",main,main.copy(id="l",hash="l"))
        val extra = listOf("UPPER_EXTRA","LOWER_EXTRA","EXCELLENT").map {
            com.blitz.downloader.data.VideoSample(it,main.copy(id=it,reason="私有理由-$it",hash=it))
        }
        val plan = com.blitz.downloader.data.VideoPlan(pair,"fixture")
        val option = com.blitz.downloader.data.VideoOption("舞蹈",plan,"",additional=extra)
        assertTrue(option.selected(emptySet()).isEmpty())
        assertEquals(4,option.selected(option.samples.map { it.selectionKey(1) }.toSet()).size)
        for (item in option.samples) {
            val selection=option.selected(setOf(item.selectionKey(1))).single()
            assertEquals(mapOf(item.role to item.clip),selection.clips)
            val files=mapOf(item.role to "file-selected")
            val body=ThresholdVideoProtocol.body(files,selection.prompt())
            assertEquals(1,Regex("input_video_reference").findAll(body).count())
            if (!item.main) assertFalse(body.contains(main.reason))
            val rows=listOf(VideoMoment(item.role,400,"动作"),VideoMoment("current",10,"越界"))
            assertEquals(listOf(rows.first()),result(files,rows=rows).frames)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ThresholdVideoProtocol.body(mapOf("current" to "file-C"),"")
        }
        assertEquals(listOf(2,2,2,2),OpenAiThresholdFrames.allocate(List(4){3},2))
        assertEquals(10,OpenAiThresholdFrames.allocate(List(8){3},2).sum())
    }

    @Test fun toolEvidenceBoundToFiles() {
        assertTrue(result().frames.isEmpty())
        assertEquals(3,result(trio).evidence.size)
        assertTrue(ThresholdVideoProtocol.body(trio,"理由").contains("video_read"))
        for (error in listOf("audio","file","call","repeat")) assertThrows(VideoFailure::class.java) { result(invalid=error) }
        assertThrows(IllegalArgumentException::class.java) { ThresholdVideoProtocol.body(pair+("lower" to "file-U"),"") }
    }

    @Test fun optionalFramesDoNotInvalidateRules() {
        val rows = listOf(9L,10,399,600,800,1000,115).map { VideoMoment("upper",it,"动作") } +
            VideoMoment("current",10,"混淆") + VideoMoment("lower",400,"短暂")
        val finding = result(rows=rows)
        assertEquals(listOf(10L,400,600,400),finding.frames.map { it.ms })
        assertEquals(5,finding.rejected)
        assertEquals("学习",finding.verdict)
    }

    @Test fun exportSeparatesVideoUsageAndRedactsSensitiveFields() {
        val usage=OpenAiUsage("gpt-6.3-astra",100,0,0,10,"default")
        val a=AiAnalysisLogEntry("a","a",videoTitle="学习",openAiUsage=listOf(usage))
        val b=AiAnalysisLogEntry("b","b",videoTitle="初判",openAiUsage=listOf(usage),reviewUsage=usage,
            candidateNotes=listOf("手选 · 10 ms","AI 已采纳 · 500 ms","自动 · 300 ms","file-private sk-secret /storage/samples.mp4"))
        val text=AiAnalysisLogFormatter.formatAllEntriesToPlainText(listOf(a,b))
        assertTrue(text.contains("已知 3/3 次"))
        assertTrue(text.contains("USD 0.003600"))
        assertEquals(1,Regex("视频复核增量").findAll(text).count())
        assertTrue(text.contains("AI 已采纳"))
        assertFalse(text.contains("file-private") || text.contains("sk-secret") || text.contains("samples.mp4"))
    }

    @Test fun neverDisplaceAnApprovedFrameSilently() {
        val old=(1L..3L).map { FramePickRecord("first",it,it,"原采纳") }
        val fresh=FramePickRecord("new",4,4,"重新学习")
        assertNull(OpenAiThresholdFrames.replace(old,null,5,null,null))
        assertEquals(old.take(2),OpenAiThresholdFrames.replace(old,null,5,null,old.last()))
        assertEquals(old.take(2),OpenAiThresholdFrames.replace(old,null,3,null,null))
        assertNull(OpenAiThresholdFrames.replace(old.take(2),5,4,fresh,null))
        assertEquals(listOf(old[1],fresh),OpenAiThresholdFrames.replace(old.take(2),5,4,fresh,old[0]))
    }

    @Test fun preservesPrimaryCoverageAndRounds() {
        assertEquals(listOf(3,3),OpenAiThresholdFrames.allocate(List(2){3}))
        assertEquals(List(4){2},OpenAiThresholdFrames.allocate(List(4){3}))
        assertEquals(List(4){2}+List(4){1},OpenAiThresholdFrames.allocate(List(8){3}))
        assertEquals(listOf(1,3),OpenAiThresholdFrames.allocate(listOf(1,3)))
    }

    @Test fun nearRequiresDistinctCurrentEvidenceAndOrdinaryTag() {
        assertTrue(BorderlineProtocol.parse("{}").isEmpty())
        val one = Borderline(1,"接近刚达标","需核实动作持续时间",listOf(0))
        val two = one.copy(tagId=2,frames=listOf(1,1))
        fun choose(rows: List<Borderline>, existing: Set<Long> = setOf(1L), extra: List<TagCandidate> = emptyList()) =
            BorderlineProtocol.choose(rows,setOf(1L,2L,3L),4L,existing,listOf(TagCandidate(2,1f))+extra,2).map { it.tagId }
        assertEquals(listOf(1L,2L),choose(listOf(two,one)))
        assertEquals(listOf(2L,1L),choose(listOf(two,one,two.copy(frames=listOf(0,2)))))
        assertTrue(choose(listOf(one.copy(tagId=3),two.copy(frames=listOf(3)),one.copy(missing="低置信度"),
            one.copy(reason="明显低于门槛"),two.copy(frames=emptyList()))).isEmpty())
        assertTrue(choose(listOf(one),setOf(1L,4L)).isEmpty())
        assertTrue(choose(listOf(two),extra=listOf(TagCandidate(4,1f,thresholdTagId=2))).isEmpty())
    }
}
