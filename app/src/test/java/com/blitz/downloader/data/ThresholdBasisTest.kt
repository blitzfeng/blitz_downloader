package com.blitz.downloader.data

import com.blitz.downloader.llm.PreferenceLearningRequest
import com.blitz.downloader.model.*
import org.junit.Assert.*
import org.junit.Test

class ThresholdBasisTest {
    @Test fun keepsConcreteReasonsAndDistinguishesUnexplainedFromUnspecified() {
        assertEquals("不够呆萌", ThresholdBasis.normalize(" 不够呆萌 "))
        assertEquals(ThresholdBasis.SPECIFIC, ThresholdBasis.mode("整体审美判断"))
        assertEquals(ThresholdBasis.AUTO, ThresholdBasis.mode(ThresholdBasis.normalize(" ")))
        val holistic = ThresholdBasis.normalize(ThresholdBasis.OVERALL_VALUE)
        assertEquals(ThresholdBasis.OVERALL, ThresholdBasis.mode(holistic))
        val ref = ThresholdReference("1", holistic)
        assertEquals(ref, PreferenceJson.decode<ThresholdReference>(PreferenceJson.encode(ref)))
        assertEquals("原来的理由", ThresholdBasis.evidence("原来的理由"))
        val pair = VideoPair(1,"可爱",2,"标签",Clip("a","",10,"a",100),Clip("b",holistic,20,"b",100))
        assertTrue(pair.prompt().contains("刚达标 · 判断方式：AI 自主分析"))
        assertTrue(pair.prompt().contains("略低 · 判断方式：整体审美判断"))
        assertFalse(pair.prompt().contains("用户理由"))
        assertFalse(VideoPlan(pair,"",VideoSample("upper",pair.upper)).prompt().contains("略低"))
        val input = PreferenceLearningRequest("")
        for (request in listOf(input.copy(thresholdImages=true),input.copy(thresholdFusion=true),
            input.copy(videoSynthesis=true),input.copy(thresholdRollup=true))) {
            assertTrue(request.prompt().contains(ThresholdBasis.GUIDANCE))
        }
        assertFalse(input.copy(historyOnly=true).prompt().contains(ThresholdBasis.GUIDANCE))
    }

    @Test fun optionalImpressionPreservesEmptyHashesAndLabelsTheNote() {
        val empty = ThresholdBasis.OVERALL_VALUE
        assertEquals(empty, ThresholdBasis.normalize(ThresholdBasis.overall("   ")))
        assertEquals("整体审美判断", ThresholdBasis.describe(empty))
        val note = "太网红脸\n少了自然感"
        val value = ThresholdBasis.normalize(ThresholdBasis.overall(" $note "))
        assertEquals(ThresholdBasis.OVERALL, ThresholdBasis.mode(value))
        assertEquals(note, ThresholdBasis.text(value))
        assertEquals(value, ThresholdBasis.normalize(value))
        assertEquals("整体审美判断 · 审美备注：$note", ThresholdBasis.evidence(value))
        assertTrue(ThresholdBasis.prompt(value).contains("审美备注"))
        assertFalse(ThresholdBasis.prompt(value).contains("用户理由"))
        assertTrue(ThresholdBasis.withinLimit(ThresholdBasis.overall("字".repeat(500))))
        assertFalse(ThresholdBasis.withinLimit(ThresholdBasis.overall("字".repeat(501))))
        assertNotEquals(PreferenceJson.hash(value), PreferenceJson.hash(empty))
        assertEquals(ThresholdBasis.SPECIFIC, ThresholdBasis.mode("整体审美判断\n原来写的理由"))
    }

    @Test fun balancedBatchesCoverEveryExampleWithinBudget() {
        val samples = ThresholdSupplements((1..52).map { ThresholdReference("p$it","") },
            (1..39).map { ThresholdReference("n$it","") })
        assertEquals("略低样例（补充 39）",ThresholdComparison.imageLabel("lower-extra-39"))
        assertEquals(4,samples.comparisonSubset().all.size)
        assertEquals(listOf("p1","n1","p2","n2"),samples.balanced().take(4).map { it.value.videoId })
        for (multi in listOf(false,true)) {
            val groups = pictureGroups(samples,listOf("star"),multi)
            assertTrue(groups.all { it.size <= if (multi) 8 else 4 })
            assertEquals(92,groups.flatten().size)
            assertEquals(samples.all.map { it.videoId }.toSet() + "star",groups.flatten().toSet())
        }
        assertEquals(1,pictureGroups(ThresholdSupplements(),emptyList(),false).size)
        assertEquals(0,mergeCalls(1))
        assertEquals(2,mergeCalls(9))
        assertEquals(3,mergeCalls(10))
        assertEquals(1,videoCalls(6))
        assertEquals(3,videoCalls(7))
        assertEquals(11,videoCalls(49))
    }
}
