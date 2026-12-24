package com.blitz.downloader.data

import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.providers.ThresholdAudit
import com.blitz.downloader.model.*
import kotlinx.coroutines.flow.first

internal fun latestCorrections(actions:List<AttributionAction>) = actions.asSequence()
    .filterNot { it.undone }.sortedByDescending { it.id }.distinctBy { it.video }
    .filter { it.verdict in setOf(GROUP_YES,GROUP_NO,GROUP_ADJUST) }.toList()

// 只把用户选择的短文字加入综合图文学习，不把反馈视频或其文件标识追加进请求。
internal suspend fun AppDatabase.corrections(excluded:Set<Long>,scope:Long=CompositeScope.KEY):Map<Long,String> {
    val names=tagDao().getAllEntities().filter { it.enableAi && it.id !in excluded }.attributionNames()
    val configured=tagThresholdDao().allExamples().map { it.tagId }.toSet()
    return latestCorrections(attributionDao().actions().first()).mapNotNull { action ->
        val actual=PreferenceJson.decode<Attribution>(action.payload) ?: return@mapNotNull null
        val original=action.analysis?.let { videoAiAnalysisDao().getById(it)?.thresholdAudit }
            ?.let { PreferenceJson.decode<ThresholdAudit>(it) }?.composite
        val origin=if(original!=null) original.scope ?: CompositeScope.KEY else
            actual.members.singleOrNull { it.role==Attribution.LEAD }?.let { CompositeScope.forLead(it.id) }
                ?.takeIf { it in configured } ?: CompositeScope.KEY
        if(origin!=scope) return@mapNotNull null
        if(!names.keys.containsAll(actual.ids+original?.attribution?.ids.orEmpty())) return@mapNotNull null
        if(actual.type!=Attribution.GROUP && original?.attribution==null) return@mapNotNull null
        action.id to buildString {
            append(action.verdict)
            if(original!=null) {
                append(" · 原评分 ${original.score ?: "无分"} · ")
                append(original.attribution?.describe(names).orEmpty())
                append(" · 原因 "+original.reason.take(140))
            }
            if(actual.type==Attribution.GROUP) append(" · 人工 "+actual.describe(names))
        }
    }.toMap()
}

internal fun compositeStats(samples:List<ThresholdAuditSample>,actions:List<AttributionAction>):List<String> {
    val decisions=actions.filter { !it.undone && it.analysis!=null }.sortedBy { it.id }.associateBy { it.analysis }
    fun ratio(n:Int,d:Int)=if(d==0) "暂无样本" else "$n/$d"
    return buildList {
        samples.distinctBy { it.id }.filter { it.audit.composite!=null }.groupBy {
            val c=it.audit.composite!!
            // 只有旧版的有效综合评分才能按通用组补全历史来源。
            Triple(c.mode,c.ruleLabel,c.scope ?: CompositeScope.KEY.takeIf { c.score!=null })
        }.forEach { (key,all) ->
            val rows=all.filter { it.audit.composite!!.score!=null && it.audit.composite.common=="pass" }
            val positive=rows.filter { it.audit.composite!!.qualifies }
            val both=positive.count { it.audit.suggested!=null }
            val comparable=rows.filter { it.audit.grades.any { g -> g.score!=null } }
            val agree=comparable.count { (it.audit.suggested!=null)==it.audit.composite!!.qualifies }
            val decisionsForPositive=positive.mapNotNull { decisions[it.id]?.verdict }
            val yes=decisionsForPositive.count { it==GROUP_YES }
            val no=decisionsForPositive.count { it==GROUP_NO }
            val missed=rows.count { it.audit.composite!!.score!!<0 && decisions[it.id]?.verdict==GROUP_YES }
            val label=if(key.first==1) "仅评估 · 模拟" else "参与建议"
            add("$label · ${all.first().audit.composite?.scopeName ?: if(key.third==null) "未采用综合对照" else "通用综合审美"} · 规则版本 ${key.second} · 有效 ${rows.size}/${all.size} · 临界 ${rows.count { it.audit.composite!!.near(it.audit.radius) }}")
            add("综合新增 ${positive.size-both} · 同时达标 $both · 无单项对照 ${rows.size-comparable.size} · 一致 ${ratio(agree,comparable.size)}")
            add("明确保留 ${ratio(yes,yes+no)} · 取消 ${ratio(no,yes+no)} · 未明确 ${positive.size-yes-no} · 漏判 $missed · 调整归因 ${rows.count { decisions[it.id]?.verdict==GROUP_ADJUST }}")
            rows.groupBy { it.audit.composite!!.attribution?.ids?.sorted().orEmpty() }.forEach { (ids,group) ->
                val labels=group.first().audit.composite!!.names
                val judged=group.mapNotNull { decisions[it.id]?.verdict }.filter { it==GROUP_NO || it==GROUP_YES }
                add(ids.joinToString(" × ") { labels[it].orEmpty() }+" · 评价 ${group.size} · 明确达标 "+ratio(judged.count { it==GROUP_YES },judged.size))
            }
        }
    }
}
