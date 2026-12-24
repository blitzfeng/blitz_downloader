package com.blitz.downloader.data

import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.*

internal fun AttributionRow?.attribution() = this?.payload?.let { PreferenceJson.decode<Attribution>(it) }
    ?.takeIf { it.valid() } ?: Attribution()

internal fun List<TagEntity>.attributionNames() = filter {
    it.id>0 && !it.categoryOnly && it.tagName!=ThresholdComparison.MODIFIER
}.associate { it.id to it.tagName }

internal const val GROUP_YES = "综合达标"
internal const val GROUP_NO = "综合略低"
internal const val GROUP_ADJUST = "调整归因"

// 与标签写入共用事务。未指定也保留修订号，避免旧会话重新激活失效归因。
internal suspend fun AppDatabase.reconcile(video:String, edit:AttributionEdit?=null, analysis:Long?=null,
    batch:Boolean=false, undo:Boolean=false) {
    val dao=attributionDao()
    val before=dao.current(video)
    if (before==null && edit==null && !undo) return
    val revision=before?.revision ?: 0
    val old=before.attribution()
    val tags=videoTagDao().getTagsForVideo(video)
    val marked=ThresholdComparison.MODIFIER in tags
    val allowed=tagDao().getAllEntities().attributionNames().filterValues { it in tags }.keys
    val valid=edit?.takeIf { it.revision==null || it.revision==revision }
    val proposed=valid?.value?.takeIf { it.valid() && (!batch || (marked && allowed.containsAll(it.ids))) }
    val latest=dao.latest(video)
    val revert=latest?.takeIf { undo && it.analysis==analysis && it.revision==revision && it.verdict=="批量采纳" }
    val target=revert?.prior?.let { PreferenceJson.decode<Attribution>(it) } ?: proposed ?: old
    val next=if (marked) target.keep(allowed) else Attribution()
    val verdict=when {
        revert!=null -> "撤销"
        valid?.verdict==GROUP_NO -> GROUP_NO
        valid?.verdict==GROUP_YES && proposed!=null && next.type==Attribution.GROUP -> GROUP_YES
        valid?.verdict==GROUP_ADJUST && proposed!=null && next.type==Attribution.GROUP -> GROUP_ADJUST
        proposed!=null && batch -> "批量采纳"
        proposed!=null -> next.source
        else -> "标签变更"
    }
    if (next==old && (valid==null || proposed==null && verdict!=GROUP_NO ||
            (latest!=null && latest.analysis==analysis && latest.verdict==verdict && latest.revision==revision))) return
    val json=PreferenceJson.encode(next)
    if (revert!=null) dao.undo(revert.id)
    dao.record(AttributionAction(video=video,analysis=analysis,prior=PreferenceJson.encode(old),
        payload=json,verdict=verdict,revision=revision+1))
    dao.put(AttributionRow(video,revision+1,json,analysis))
    if (analysis!=null && verdict in setOf(GROUP_YES,GROUP_NO))
        thresholdVideoDao().get(analysis)?.takeIf { CompositeScope.isGroup(it.tagId) }?.let {
            thresholdVideoDao().decide(analysis,if(verdict==GROUP_YES) "达标" else "略低")
        }
    dao.clear(video)
    dao.members(next.members.map { AttributionMember(video,it.id,it.role,it.percent) })
}

internal suspend fun AppDatabase.pendingAttribution(video:String,analysis:Long,single:Long?) {
    val dao=attributionDao()
    val current=dao.current(video)
    if(current!=null && (current.attribution().members.isNotEmpty() || current.analysis==analysis && dao.latest(video)?.verdict!="撤销")) return
    val audit=videoAiAnalysisDao().getById(analysis)?.takeIf { it.awemeId==video }?.thresholdAudit
        ?.let { PreferenceJson.decode<com.blitz.downloader.llm.providers.ThresholdAudit>(it) }
    val a=single?.let { Attribution.single(it,Attribution.AI) }
        ?: audit?.composite?.takeIf { it.suggested }?.attribution ?: return
    dao.save(AttributionDraft(analysis,video,PreferenceJson.encode(a),current?.revision ?: 0L))
}

internal suspend fun AppDatabase.settleAttribution(video:String,analysis:Long,done:Boolean) {
    val dao=attributionDao()
    val draft=dao.draft(analysis) ?: return
    val a=PreferenceJson.decode<Attribution>(draft.payload)
    val tags=videoTagDao().getTagsForVideo(video)
    if (draft.video==video && a!=null && ThresholdComparison.MODIFIER in tags &&
        tagDao().getAllEntities().attributionNames().filterValues { it in tags }.keys.containsAll(a.ids)) {
        reconcile(video,AttributionEdit(a,revision=draft.revision),analysis,true)
    } else if (!done) return
    dao.discard(analysis)
}

internal suspend fun AppDatabase.attributed(filter:AttributionFilter): Set<String> {
    val rows=attributionDao().all().associateBy { it.video }
    return videoTagDao().getAwemeIdsByTag(ThresholdComparison.MODIFIER).filterTo(mutableSetOf()) {
        filter.matches(rows[it].attribution())
    }
}

internal suspend fun AppDatabase.applyUniform(ids:List<String>,tags:List<String>,edit:AttributionEdit?,
    repo:VideoTagRepository) = repo.withTagEdits {
    if (tags.isNotEmpty()) repo.addTagsAsUserEdit(ids,tags)
    if (edit!=null) ids.distinct().forEach { video ->
        if (edit.remove) {
            val current=repo.getTagsForVideo(video)
            if (ThresholdComparison.MODIFIER in current)
                repo.setTagsAsUserEdit(video,current-ThresholdComparison.MODIFIER,includeModifierFeedback=false)
        } else reconcile(video,edit,batch=true)
    }
}
