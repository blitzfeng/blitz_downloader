package com.blitz.downloader.data

import com.blitz.downloader.data.db.ThresholdVideoCheck
import com.blitz.downloader.llm.*
import com.blitz.downloader.llm.providers.*
import org.junit.Assert.*
import org.junit.Test

class ThresholdAuditTest {
    private val one = Borderline(1,"表现接近","笑容能否一直延续",listOf(0,1),1,"dynamic")
    private val two = one.copy(tagId=2,score=-1,kind="aesthetic",missing="感染力一般")
    private fun evaluate(vararg items: Borderline, positive: Long?=null, radius: Int=1, existing: Set<Long> = setOf(1,2)) =
        BorderlineProtocol.evaluate(items.toList(),mapOf(1L to "甲",2L to "乙"),3,existing,
            listOfNotNull(positive?.let { TagCandidate(3,0.2f,thresholdTagId=it) }),2,radius)

    @Test fun bothSidesRespectAttributionAndNeverUploadAesthetics() {
        assertEquals("dynamic",evaluate(one,two,positive=1).queue().single().kind)
        assertEquals("manual",evaluate(one,two,positive=2).queue().single().kind)
        assertEquals(listOf(1L,2L),evaluate(two,one).queue().map { it.tagId })
        assertEquals("manual",evaluate(one.copy(missing="")).queue().single().kind)
        assertTrue(evaluate(one,existing=setOf(1,3)).queue().isEmpty())
        assertTrue(evaluate(one,existing=emptySet()).queue().isEmpty())
    }
    @Test fun sensitivityDoesNotChangeTheInitialSuggestion() {
        for (radius in 0..2) for (score in -3..3) {
            val audit=evaluate(one.copy(score=score),positive=1,radius=radius)
            assertEquals(1L,audit.suggested)
            assertEquals(score in -radius..radius,audit.queue().isNotEmpty())
        }
    }
    @Test fun badEvidenceDoesNotCreateAVideoRequest() {
        listOf(one.copy(score=4),one.copy(kind="unknown",score=0),one.copy(frames=listOf(3)),
            one.copy(frames=emptyList()),one.copy(tagId=4),one.copy(reason="")).forEach {
            assertTrue(evaluate(it).queue().isEmpty())
        }
        assertTrue(evaluate(one,one).queue().isEmpty())
        assertEquals("模型未返回该组评分",evaluate().grades.first().label)
        val parsed=BorderlineProtocol.parse("""{"borderlineThresholds":[{"tagId":"1","reason":"接近","missing":"审美","frames":[0],"score":-1,"kind":"aesthetic"},{}]}""")
        assertEquals(-1,parsed.first().score)
        assertEquals(1,evaluate(*parsed.toTypedArray()).discarded)
    }
    @Test fun statisticsExcludeSkippedAndUnknownResults() {
        val positive=evaluate(one,positive=1)
        val samples=listOf(ThresholdAuditSample(1,positive,ThresholdChoice(below=listOf(1))),
            ThresholdAuditSample(2,positive,ThresholdChoice()),ThresholdAuditSample(3,positive,null),
            ThresholdAuditSample(4,evaluate(two),ThresholdChoice(2)))
        val row=ThresholdVideoCheck(1,"id","batch",1,"甲","",true,true,"复核完成","",
            verdict="略低",decision="略低",metrics="USD 0.010000")
        val stats=thresholdStats(samples,listOf(row,row.copy(analysisId=2,verdict="证据不足"))).joinToString()
        assertTrue(stats.contains("保留 0/1"))
        assertTrue(stats.contains("改变初判 1/1"))
        assertTrue(stats.contains("与人工一致 1/1"))
        assertTrue(stats.contains("明确改为略低 1/1"))
        assertTrue(stats.contains("人工补选或改归因 1"))
    }
}
