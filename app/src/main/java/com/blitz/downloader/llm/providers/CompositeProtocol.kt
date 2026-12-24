package com.blitz.downloader.llm.providers

import com.blitz.downloader.llm.*
import com.blitz.downloader.model.*
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlin.math.abs

data class CompositeResult(
    val mode:Int, val score:Int?=null, val attribution:Attribution?=null,
    val reason:String="", val missing:String="", val kind:String="", val frames:List<Int> = emptyList(),
    val common:String="unknown",val problem:String="",val suggested:Boolean=false,
    val version:Long?=null, val names:Map<Long,String> = emptyMap(),val reference:String="",val versions:List<Long>?=null,
    val scope:Long?=null, val scopeName:String?=null
) {
    val qualifies get() = common=="pass" && score!=null && score>=0
    fun near(radius:Int) = score!=null && abs(score)<=radius && common=="pass"
    val ruleLabel get() = versions?.takeIf { it.isNotEmpty() }?.joinToString("+") ?: version?.toString() ?: "无"
    fun title() = CompositeScope.modes[mode]+" · "+(scopeName ?: CompositeScope.NAME)+" "+relativeScore(score)+
        (if (suggested) " · 建议夯" else if (mode==1 && qualifies) " · 模拟达标" else "")+
        (if (problem.isNotBlank()) " · $problem" else "")
    fun detail() = listOfNotNull(title(),attribution?.describe(names),reason,missing,
        "通用条件 $common · 当前帧 ${frames.joinToString()} · 规则版本 $ruleLabel $reference")
        .filter { it.isNotBlank() }.joinToString("\n")
}

internal object CompositeProtocol {
    private val str=GeminiSchema("STRING")
    private val int=GeminiSchema("INTEGER")
    private fun obj(vararg props:Pair<String,GeminiSchema>)=
        GeminiSchema("OBJECT",properties=props.toMap(),required=props.map { it.first })
    fun schema(base:GeminiSchema):GeminiSchema {
        val member=obj("tagId" to str,"role" to str,"percent" to int)
        val fields=base.properties.orEmpty()+mapOf("commonVerdict" to str,
            "composite" to obj("referenceLeadId" to str,"status" to str,"score" to int,"kind" to str,"reason" to str,"missing" to str,
                "frames" to GeminiSchema("ARRAY",items=int),"members" to GeminiSchema("ARRAY",items=member)))
        return GeminiSchema("OBJECT",properties=fields,required=fields.keys.toList())
    }

    fun parse(raw:String,mode:Int):CompositeResult {
        var common="unknown"
        return runCatching {
            val root=JsonParser.parseString(raw).asJsonObject
            common=root["commonVerdict"]?.asString ?: "unknown"
            val row=root["composite"].asJsonObject
            val scope=row.get("referenceLeadId")?.let {
                val id=it.asString.toLong()
                if(id==0L) CompositeScope.KEY else CompositeScope.forLead(id)
            }
            val reason=row["reason"].asString.trim().take(400)
            val missing=row["missing"].asString.trim().take(250)
            if (row["status"].asString!="scored") return CompositeResult(mode,common=common,reason=reason,
                missing=missing,problem="证据不足或无适用组合",scope=scope)
            val members=row["members"].asJsonArray.map { node ->
                val item=node.asJsonObject
                Contributor(item["tagId"].asString.toLong(),item["role"].asString,
                    item["percent"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull())
            }
            val a=Attribution(Attribution.GROUP,members,Attribution.AI,Attribution.AI)
            val clean=if(a.validShares()) a else a.clearShares()
            val score=row["score"].asString.toInt()
            val kind=row["kind"].asString
            require(clean.valid() && score in -3..3 && reason.isNotBlank() && kind in listOf("dynamic","aesthetic","clear"))
            CompositeResult(mode,score,clean,reason,missing,kind,row["frames"].asJsonArray.map { it.asString.toInt() }.distinct(),common,scope=scope)
        }.getOrElse { CompositeResult(mode,common=common,problem="综合响应缺失或无效") }
    }

    fun merge(request:TagSuggestionRequest, result:CompositeResult?, candidates:List<TagCandidate>,
              existing:Set<Long>,allowed:Set<Long>): Pair<List<TagCandidate>,CompositeResult?> {
        val groups=request.thresholds.filter { CompositeScope.isGroup(it.ordinaryTagId) }.associateBy { it.ordinaryTagId }
        if(groups.isEmpty() || request.compositeMode==0) return candidates to null
        val modifier=groups.values.first().modifierTagId
        val c=result ?: CompositeResult(request.compositeMode,problem="综合响应缺失")
        val lead=c.attribution?.members?.singleOrNull { it.role==Attribution.LEAD }?.id
        val expected=lead?.takeIf { it in 1..Long.MAX_VALUE+CompositeScope.KEY }?.let { CompositeScope.forLead(it) }
            ?.takeIf { it in groups } ?: CompositeScope.KEY
        // 旧协议只发送过通用组，只有这一种情况允许省略来源。
        val reported=c.scope ?: CompositeScope.KEY.takeIf { groups.keys==setOf(CompositeScope.KEY) }
        val group=groups[expected]
        val matched=group!=null && expected==reported
        val common=if(request.commonThresholdRules.isNullOrBlank()) "pass" else c.common
        val singles=candidates.filterNot { it.tagId==modifier && (common!="pass" || modifier in existing) }
        val present=existing + singles.map { it.tagId } - singles.flatMap { it.replacesTagIds }.toSet()
        val vocab=request.tagVocabulary.associateBy { it.tagId }
        val ids=c.attribution?.ids.orEmpty()
        val invalid=ids.any { id -> id==modifier || id !in allowed || id !in present || id !in vocab ||
            generateSequence(vocab[id]?.parentTagId) { vocab[it]?.parentTagId }.take(vocab.size).any { it in ids } }
        val exclusive=(request.tagVocabulary+request.categoryOnlyGroups).filter { it.isExclusiveCategory }.map { it.tagId }.toSet()
        val conflict=ids.groupBy { vocab[it]?.parentTagId }.any { (parent,children) ->
            parent in exclusive && children.size>1 && (children.size>2 || singles.none {
                it.action=="coexist" && it.changeReason.isNotBlank() && it.coexistingTagIds.containsAll(children)
            })
        }
        val problem=when {
            c.score==null -> c.problem
            group==null -> "主导组未提供且没有通用对照"
            !matched -> "综合参考组与主导属性不匹配"
            c.score !in -3..3 || c.reason.isBlank() || modifier !in vocab -> "综合依据无效"
            invalid || conflict || c.attribution?.valid()!=true -> "参与属性无效"
            c.frames.isEmpty() || c.frames.any { it !in 0..request.keyFrames.size } -> "证据帧无效"
            else -> ""
        }
        val checked=c.copy(score=c.score.takeIf { problem.isBlank() },attribution=c.attribution.takeIf { problem.isBlank() },
            names=vocab.filterKeys { it in ids }.mapValues { it.value.name },common=common,suggested=false,
            scope=expected.takeIf { matched },
            scopeName=if(!matched) null else if(expected==CompositeScope.KEY) "通用综合审美" else group?.ordinaryTagName,
            reference=if(!matched || group==null) "未采用综合对照" else buildString {
                append("参考图 ${group.labelledFrames().size} 张 · ")
                append(if(group.preferenceRule.isNullOrBlank()) "仅样例" else "已使用本组规则")
                if(expected==CompositeScope.KEY) append(if(lead==null) " · 无唯一主导，使用通用组" else " · 本次无匹配专属对照，使用通用组")
            },
            problem=if(common!="pass") "通用条件未通过或未确认" else problem)
        if(request.compositeMode!=2 || !checked.qualifies || modifier in present) return singles to checked
        // 夯是本地按门槛合并出的修饰项，不使用贡献度推算识别置信度。
        return (singles+TagCandidate(modifier,1f,checked.frames,ThresholdComparison.MODIFIER,
            changeReason=checked.reason,compositeDecision=true)) to checked.copy(suggested=true)
    }
}
