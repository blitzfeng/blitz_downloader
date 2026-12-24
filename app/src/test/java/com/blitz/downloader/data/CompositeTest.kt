package com.blitz.downloader.data

import com.blitz.downloader.model.*
import com.blitz.downloader.llm.*
import com.blitz.downloader.llm.providers.*
import org.junit.Test
import org.junit.Assert.*

class CompositeTest {
    private val group=Attribution(Attribution.GROUP,listOf(Contributor(12,"lead",70),Contributor(3,"support",30)))
    private val tags=listOf(TagWordEntry(12,"性感"),TagWordEntry(3,"纯欲"),TagWordEntry(99,"夯"))
    private val img=ImagePart(byteArrayOf(1),true)
    private fun input(mode:Int=2)=TagSuggestionRequest(img,listOf(img),"",tags,thresholds=listOf(
        TagThresholdSuggestion(CompositeScope.KEY,CompositeScope.NAME,99,"","",img,img)),compositeMode=mode)
    private val ordinary=listOf(TagCandidate(12,.94f),TagCandidate(3,.86f))
    private val good=CompositeResult(2,0,group,"整体表现与刚达标相当",kind="aesthetic",frames=listOf(1),common="pass")
    private fun evaluate(r:TagSuggestionRequest=input(),c:CompositeResult?=good,
        items:List<TagCandidate> = ordinary,existing:Set<Long> = emptySet())=
        CompositeProtocol.merge(r,c,items,existing,setOf(3,12,99))

    @Test fun scopedJudgmentMustMatchTheUniqueLead() {
        val sex=CompositeScope.forLead(12)
        val pure=CompositeScope.forLead(3)
        val base=input().thresholds.single()
        val request=input().copy(thresholds=listOf(base,base.copy(ordinaryTagId=sex,ordinaryTagName="性感主导"),
            base.copy(ordinaryTagId=pure,ordinaryTagName="纯欲主导")))
        assertTrue(evaluate(request,good.copy(scope=sex)).second!!.suggested)
        val swapped=group.copy(members=group.members.map { it.copy(role=if(it.id==3L) "lead" else "support") })
        assertTrue(evaluate(request,good.copy(attribution=swapped,scope=pure)).second!!.suggested)
        for (wrong in listOf(null,pure,CompositeScope.KEY)) {
            val single=ordinary+TagCandidate(99,.91f,thresholdTagId=3)
            val result=evaluate(request,good.copy(scope=wrong),single)
            assertNull(result.second!!.score)
            assertEquals(single,result.first)
            val rejected=ThresholdAuditSample(5,ThresholdAudit(1,null,emptyList(),0,result.second),null)
            assertTrue(compositeStats(listOf(rejected),emptyList()).first().contains("未采用综合对照"))
        }
        val joint=group.copy(members=group.members.map { it.copy(role="lead") })
        assertTrue(evaluate(request,good.copy(attribution=joint,scope=CompositeScope.KEY)).second!!.suggested)
        val fallback=request.copy(thresholds=request.thresholds.filterNot { it.ordinaryTagId==sex })
        assertTrue(evaluate(fallback,good.copy(scope=CompositeScope.KEY)).second!!.suggested)
        assertNull(evaluate(fallback.copy(thresholds=fallback.thresholds.drop(1)),good.copy(scope=pure)).second!!.score)
        assertTrue(TagSuggestionRequestBuilder.openAiText(request).toString().contains("组号 12"))
        val json="""{"commonVerdict":"pass","composite":{"referenceLeadId":"12","status":"scored","score":0,"reason":"可比",
            "missing":"","kind":"clear","frames":[1],"members":[{"tagId":"12","role":"lead","percent":0},{"tagId":"3","role":"support","percent":0}]}}"""
        assertEquals(sex,CompositeProtocol.parse(json,2).scope)
    }

    @Test fun groupsAndSimilarityUseOnlyStableIds() {
        val a=CompositeScope.forLead(12)
        val b=CompositeScope.forLead(3)
        val all=listOf(a,CompositeScope.KEY,b)
        assertEquals(listOf(a,CompositeScope.KEY),CompositeRanking.order(all,setOf(12,3),12))
        assertEquals(listOf(CompositeScope.KEY),CompositeRanking.order(all,setOf(5),5))
        assertEquals(listOf(CompositeScope.KEY),CompositeRanking.order(all,setOf(5,7),null))
        assertEquals(listOf(CompositeScope.KEY,b,a),CompositeRanking.order(all,emptySet(),null))
        val target=setOf(3L,4L)
        val values=listOf(target,setOf(3L),setOf(3L,9L,10L),setOf(5L))
        val ranks=values.map { CompositeRanking.similarity(target,it) }
        assertTrue(ranks.zipWithNext().all { it.first>it.second })
    }

    @Test fun sharesAndRoles() {
        assertTrue(group.valid())
        assertFalse(group.copy(members=group.members+group.members.first()).valid())
        assertTrue(group.copy(members=group.members.map { it.copy(role="lead",percent=null) }).valid())
        assertEquals(listOf(70,30),group.clearShares().adjust(12,14).members.map { it.percent })
        val three=group.copy(members=group.members+Contributor(4,"support",15))
        assertFalse(three.valid())
        for(n in 0..20) assertTrue(three.adjust(4,n).valid())
        assertEquals(listOf(55,30,15),three.copy(members=listOf(Contributor(12,"lead",55),
            Contributor(3,"support",30),Contributor(4,"support",15))).adjust(12,11).members.map { it.percent })
        assertTrue(AttributionFilter(lead=12,includes=setOf(3)).matches(group))
        assertFalse(AttributionFilter(lead=3).matches(group))
        assertEquals("",group.keep(setOf(12)).type)
        assertEquals(three.clearShares().members.take(2),three.keep(setOf(3,12)).members)
        val many=Attribution(Attribution.GROUP,(1L..21L).map { Contributor(it) })
        assertEquals(many,many.adjust(1,12))
    }

    @Test fun auditCopyIsSafeAndDoesNotInventConfidence() {
        val (items,result)=evaluate()
        val entry=AiAnalysisLogEntry("id","video",videoTitle="合成",status=AiAnalysisLogStatus.SUCCESS,
            suggestedTags=items,openAiUsage=listOf(OpenAiUsage("mock")),
            candidateNotes=listOf(result!!.detail(),"sk-private file-hidden /storage/secret.mp4","data:image/jpeg;base64,RAW"))
        val log=AiAnalysisLogFormatter.formatEntryToPlainText(entry)
        assertTrue(log.contains("参与建议") && log.contains("综合审美达标") && log.contains("参考图 2 张"))
        for (s in listOf("sk-private","file-hidden","secret.mp4","RAW","100%")) assertFalse(s,log.contains(s))
        assertNull(SuggestedTagCodec.decode(SuggestedTagCodec.encode(items,emptyMap()))[99L]!!.confidence)
    }

    @Test fun explicitFeedbackOnly() {
        val rows=(1L..4L).map { ThresholdAuditSample(it,ThresholdAudit(1,null,emptyList(),0,good.copy(suggested=true)),null) }
        val choices=listOf(GROUP_YES,GROUP_YES,GROUP_NO,"跳过").mapIndexed { i,v ->
            com.blitz.downloader.data.db.AttributionAction(i+1L,"v$i",i+1L,"","",v,1)
        }
        val lines=compositeStats(rows+rows.first(),choices+choices.first()).joinToString()
        assertTrue(lines,lines.contains("保留 2/3") && lines.contains("取消 1/3"))
        assertTrue(compositeStats(rows,emptyList()).joinToString().contains("暂无样本"))
        assertEquals(2,latestCorrections(choices.drop(1)+choices.first().copy(undone=true)).size)
    }

    @Test fun observationsCanMoveButJudgmentsCannot() {
        val high=Clip("a","旧理由",100,"sha-a",500)
        val low=Clip("b","",100,"sha-b",500)
        val pair=VideoPair(3,"纯欲",99,"旧定义",high,low)
        val source=VideoPlan(pair,"owner")
        val changed=high.copy(reason="改主导属性")
        val target=VideoPlan(pair.copy(tag=CompositeScope.KEY,upper=low,lower=changed),"owner",VideoSample("lower",changed))
        val f=VideoFinding("旧结论","达标",mapOf("upper" to listOf(100L)),listOf(VideoMoment("upper",100,"片段")),
            0,OpenAiUsage("mock"),mapOf("upper" to "客观表现","lower" to "另一条"))
        val reused=source.observationFor(target,f)!!
        assertEquals(mapOf("lower" to "客观表现"),reused.observations)
        assertEquals("lower",reused.frames.single().role)
        assertTrue(reused.rule.isEmpty() && reused.verdict.isEmpty())
        assertNull(source.observationFor(target,f.copy(observations=null)))
        assertNull(source.observationFor(target.copy(permission="other"),f))
        assertNull(source.observationFor(target.copy(single=VideoSample("lower",changed.copy(hash="new"))),f))
        assertNull(source.observationFor(target.copy(pair=pair),f))
    }

    @Test fun independentRoutes() {
        val (result,audit)=evaluate()
        assertEquals(listOf(12L,3L,99L),result.map { it.tagId })
        assertTrue(audit!!.suggested)
        assertTrue(audit.near(0))
        assertFalse(good.copy(score=-2).near(1))
        assertTrue(good.copy(score=2).near(2))
        assertNull(result.last().thresholdTagId)
        assertEquals(ordinary,evaluate(input(1),good.copy(mode=1)).first)
        assertEquals(ordinary,evaluate(input(0).copy(thresholds=emptyList())).first)
        assertEquals(ordinary,evaluate(c=good.copy(score=-1)).first)
        assertEquals(ordinary,evaluate(existing=setOf(99L)).first)
        val single=ordinary+TagCandidate(99,.9f,thresholdTagId=3)
        assertEquals(single,evaluate(items=single).first)
        assertEquals(single,evaluate(c=null,items=single).first)
        assertEquals(ordinary,evaluate(input().copy(commonThresholdRules="必须满足"),good.copy(common="fail"),single).first)
    }

    @Test fun invalidEvidenceDoesNotAddModifier() {
        assertEquals(ordinary,evaluate(c=good.copy(frames=listOf(2))).first)
        assertEquals(ordinary,evaluate(input().copy(tagVocabulary=tags.map { if(it.tagId==3L) it.copy(parentTagId=12) else it })).first)
        val siblings=input().copy(tagVocabulary=tags.map { it.copy(parentTagId=50L) },
            categoryOnlyGroups=listOf(TagWordEntry(50L,"互斥",isExclusiveCategory=true)))
        assertEquals(ordinary,evaluate(siblings).first)
        assertEquals(1,evaluate(items=ordinary.take(1)).first.size)
        val raw="""{"commonVerdict":"pass","composite":{"status":"scored","score":0,"reason":"可比","missing":"",
          "kind":"clear","frames":[1],"members":[{"tagId":"12","role":"lead","percent":75},{"tagId":"3","role":"support","percent":30}]}}"""
        assertTrue(CompositeProtocol.parse(raw,2).attribution!!.members.all { it.percent==null })
        assertNull(CompositeProtocol.parse(raw.replace("\"score\":0","\"score\":5"),2).score)
        assertNull(CompositeProtocol.parse(raw.replace("\"3\"","\"12\""),2).score)
    }
}
