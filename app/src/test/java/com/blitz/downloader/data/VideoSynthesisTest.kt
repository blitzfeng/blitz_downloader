package com.blitz.downloader.data

import com.blitz.downloader.llm.OpenAiUsage
import com.blitz.downloader.llm.providers.VideoFinding
import com.blitz.downloader.llm.providers.VideoMoment
import com.blitz.downloader.model.*
import org.junit.Assert.*
import org.junit.Test

class VideoSynthesisTest {
    private val a = Clip("local-id-a","持续",10,"hash-a",1200)
    private val b = Clip("local-id-b","短暂",10,"hash-b",1200)
    private val pair = VideoPair(5,"舞蹈",9,"标签定义",a,b)
    private val both = VideoPlan(pair,"private-permission")
    private val upper = both.copy(single=VideoSample("upper",a))
    private val lower = both.copy(single=VideoSample("lower",b))
    private val rule = PreferenceRule("threshold",pair.scope,"最低要求",emptyList(),emptyList(),
        emptyList(),emptyList(),listOf("S1"),emptyList(),false)

    @Test fun newestDistinctEvidenceWinsWithoutLosingAnIndependentSide() {
        val first = VideoBasis("1",both)
        val second = VideoBasis("2",upper)
        val third = VideoBasis("3",lower)
        assertEquals(listOf(first),SynthesisPlan.select(listOf(first,second,third)))
        assertEquals(listOf(second,first),SynthesisPlan.select(listOf(second,first,third)))
        assertEquals(listOf(third,second),SynthesisPlan.select(listOf(third,second,first,second)))
        assertTrue(upper.matchesBasis(pair.copy(lower=b.copy(reason="改动")),upper.single))
        assertFalse(both.matchesBasis(pair.copy(lower=b.copy(reason="改动")),null))
        assertFalse(upper.matchesBasis(pair.copy(definition="改动"),upper.single))
        assertFalse(upper.matchesBasis(pair,VideoSample("upper",a.copy(hash="changed"))))
    }

    @Test fun recalibrationUsesCurrentReasonsButNotTheOldVerdict() {
        val now = pair.copy(upper=a.copy(reason=ThresholdBasis.overall("看整体")),lower=b.copy(reason=""))
        val rebound = both.rebind(now,null)!!
        assertFalse(both.matchesBasis(now,null))
        assertNull(both.rebind(now.copy(lower=b.copy(hash="new")),null))
        assertNull(both.rebind(now.copy(definition="changed"),null))
        assertNull(upper.rebind(now,VideoSample("lower",a)))
        val input = SynthesisPlan(listOf(VideoBasis("node",rebound,revised=true)),"")
        val old = VideoFinding("旧主观判断","学习",emptyMap(),emptyList(),0,OpenAiUsage("fixture"))
        val current = input.request(listOf(old.copy(observations=mapOf("upper" to "转身","lower" to "站立"))))
        assertTrue(current.input.contains("转身") && current.input.contains("看整体"))
        assertFalse(current.input.contains("旧主观判断") || current.input.contains("短暂"))
        assertTrue(input.anchors(listOf(old)).isEmpty())
        val anchors = input.anchors(listOf(old.copy(observations=mapOf("upper" to "转身","lower" to "站立"))))
        assertEquals(setOf("转身","站立"),anchors.values.map { it.getValue("observation") }.toSet())
        assertFalse(anchors.toString().contains("旧主观判断"))
        assertTrue(current.explicitSources!!.isEmpty())
        val legacy = input.request(listOf(old))
        assertTrue(legacy.input.contains("historicalConclusion") && legacy.input.contains("旧主观判断"))
        assertTrue(legacy.images.isEmpty())
    }

    @Test fun onlyTextAndLocalAliasesReachProvider() {
        val input = SynthesisPlan(listOf(VideoBasis("internal-node",both,"人工编辑")),"通用条件")
        val result = VideoFinding("观察","学习",emptyMap(),listOf(VideoMoment("upper",20,"私有画面")),0,OpenAiUsage("fixture"))
        val request = input.request(listOf(result))
        assertTrue(request.images.isEmpty() && request.videoSynthesis && request.merging)
        for (s in listOf("通用条件","标签定义","观察","人工编辑","持续","短暂","S1")) assertTrue(request.input.contains(s))
        for (s in listOf("internal-node","private-permission","hash-a","local-id-a","私有画面")) assertFalse(request.prompt().contains(s))
        assertEquals(listOf("internal-node"), input.checked(listOf(rule))!!.sourceNodeIds)
        assertFalse(input.checked(listOf(rule))!!.insufficientEvidence)
    }

    @Test fun wrongSourceTagOrScopeFailsAndMissingMainSideNeedsReview() {
        val input = SynthesisPlan(listOf(VideoBasis("1",upper)),"")
        assertNull(input.checked(listOf(rule.copy(sourceNodeIds=emptyList()))))
        assertNull(input.checked(listOf(rule.copy(tagIds=listOf(5L,10L)))))
        assertNull(input.checked(listOf(rule.copy(scope="tag"))))
        assertNull(input.checked(listOf(rule,rule)))
        assertTrue(input.checked(listOf(rule))!!.insufficientEvidence)
        val legacy = PreferenceJson.decode<StudyUnit>("""{"kind":"VIDEO","slot":"video:5:pair","batch":"old","label":"主样例"}""")!!
        assertFalse(legacy.synthesis || legacy.evidenceOnly)
    }
}
