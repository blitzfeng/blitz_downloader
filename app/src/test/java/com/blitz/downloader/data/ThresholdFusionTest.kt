package com.blitz.downloader.data

import com.blitz.downloader.activity.studyStatus
import com.blitz.downloader.activity.displayStatus
import com.blitz.downloader.data.db.AiPreferenceRuleProfileEntity
import com.blitz.downloader.model.*
import org.junit.Assert.*
import org.junit.Test

class ThresholdFusionTest {
    private val input = FusionInput(40,9,"标签定义","通用限制","主图达标","接近但不足",
        1234567,7654321,"已编辑图文","视频观察")
    private val rule = PreferenceRule("threshold",listOf(9L,40L),"判断依据",emptyList(),emptyList(),
        emptyList(),emptyList(),listOf("P","V"),emptyList(),false)

    @Test fun fusionSendsOnlyTextAndEnforcesBothSources() {
        val req = input.request()
        assertTrue(req.images.isEmpty() && req.thresholdFusion && !req.videoSynthesis)
        assertTrue(req.prompt().contains("通用限制"))
        assertTrue(req.prompt().contains("已编辑图文"))
        assertTrue(req.prompt().contains("视频观察"))
        assertFalse(req.prompt().contains("1234567"))
        assertEquals(input.sources,input.checked(listOf(rule))!!.sourceNodeIds)
        assertNull(input.checked(listOf(rule.copy(scope="tag"))))
        assertNull(input.checked(listOf(rule.copy(sourceNodeIds=listOf("P")))))
        assertNull(input.checked(listOf(rule.copy(tagIds=listOf(9L,41L)))))
        assertNull(input.checked(listOf(rule.copy(representativeCaseIds=listOf("old")))))
        assertNull(input.checked(listOf(rule,rule)))
    }

    @Test fun sourceChangesCannotReuseOldText() {
        fun matches(other: FusionInput) = input.matches(other.pictures,other.video,other.pictureText,other.videoText,other.common)
        assertTrue(matches(input))
        assertFalse(matches(input.copy(pictures=2)))
        assertFalse(matches(input.copy(video=5)))
        assertFalse(matches(input.copy(videoText="另一版")))
        assertFalse(matches(input.copy(common="条件变化")))
        assertFalse(input.matches(null,null,null,null,input.common))
    }

    @Test fun disabledVersionIsNotMarkedAsEnabledInHistory() {
        val profile = AiPreferenceRuleProfileEntity(1L,"fusion","ACTIVE",PreferenceJson.encode(listOf(rule)),
            "{}",PreferenceJson.encode(mapOf(rule.scopeKey to PreferenceRuleOverride(enabled = false))),"{}",0L,0L)
        assertEquals("DISABLED",profile.displayStatus())
        assertEquals("DISABLED",studyStatus("READY_FOR_REVIEW",null,listOf(profile.displayStatus()),emptySet()))
        assertEquals("ACTIVE",profile.copy(overridesJson="{}").displayStatus())
        assertEquals("DRAFT",profile.copy(status="DRAFT").displayStatus())
        val other = rule.copy(tagIds=listOf(9L,41L))
        assertEquals("ACTIVE",profile.copy(rulesJson=PreferenceJson.encode(listOf(rule,other))).displayStatus())
    }

    @Test fun olderVideoIsNotPendingWhenSummaryWasEnabled() {
        val unit = StudyUnit(StudyKind.VIDEO,"test","video:40:pair","主样例对照",40L)
        fun label(states: List<String>, tags: Set<Long> = emptySet()) =
            studyStatus("READY_FOR_REVIEW",unit,states,tags)
        assertEquals("SUPERSEDED",label(listOf("DRAFT"),setOf(40L)))
        assertEquals("READY_FOR_REVIEW",label(listOf("DRAFT"),setOf(41L)))
        assertEquals("ACTIVE",label(listOf("ACTIVE","ARCHIVED")))
        assertEquals("ARCHIVED",label(listOf("ARCHIVED")))
        assertEquals("FINISHED",label(emptyList()))
        assertEquals("STALE",studyStatus("STALE",unit,emptyList(),setOf(40L)))
        assertEquals("FAILED",studyStatus("FAILED",unit,emptyList(),setOf(40L)))
    }
}
