package com.blitz.downloader.data

import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.*

internal suspend fun AppDatabase.annotatedReason(scope:Long,video:String,reason:String):String {
    if(!CompositeScope.isGroup(scope)) return reason
    val dao=attributionDao()
    val data=(if(scope==CompositeScope.KEY) dao.annotation(video) else dao.annotation(scope,video)) ?: return reason
    val a=PreferenceJson.decode<Attribution>(data) ?: return reason
    val names=tagDao().getAllEntities().filter { it.enableAi }.attributionNames()
    if(!names.keys.containsAll(a.ids)) return reason
    val note = "本条属性标注（仅供本条参考）"+a.describe(names)
    return when (ThresholdBasis.mode(reason)) {
        ThresholdBasis.SPECIFIC -> "$reason\n$note"
        ThresholdBasis.OVERALL -> ThresholdBasis.overall(listOf(ThresholdBasis.text(reason),note).filter { it.isNotBlank() }.joinToString("\n"))
        ThresholdBasis.AUTO -> ThresholdBasis.overall("AI 自主分析，无用户理由。$note")
    }
}

internal suspend fun AppDatabase.referenceHash(pair:TagThresholdExamples?,refs:List<TagThresholdLearningExample>):String {
    val base=thresholdReferenceHash(pair,refs)
    if(pair==null || !CompositeScope.isGroup(pair.tagId)) return base
    val names=tagDao().getAllEntities().filter { it.enableAi }.attributionNames()
    val data=attributionDao().scopeAnnotations(pair.tagId).sortedBy { it.video }.map { row ->
        val a=PreferenceJson.decode<Attribution>(row.payload)
        listOf(row.video,row.payload,a?.describe(names))
    }
    return PreferenceJson.hash(base+PreferenceJson.encode(data))
}

// 复用门槛样例和学习界面的展示模型，仅在门槛作用域内解析，不加入标签库。
internal fun compositeDescriptor() = TagEntity(CompositeScope.NAME,id=CompositeScope.KEY,description=CompositeScope.GUIDE)

internal suspend fun AttributionDao.scopeAnnotations(scope:Long) =
    if(scope==CompositeScope.KEY) annotations() else annotations(scope)

internal fun TagEntity.canLead() = id>0 && enableAi && !categoryOnly && tagName!=ThresholdComparison.MODIFIER

internal fun TagEntity.leadDescriptor() = TagEntity(CompositeScope.title(tagName),id=CompositeScope.forLead(id),
    description=CompositeScope.GUIDE+" 本组只适用于「$tagName」主导的组合。区分辅助属性带来的差异，不能套用其他主导组的标准。主导属性定义为 $description")

internal fun List<TagEntity>.withCompositeScopes() =
    this + compositeDescriptor() + filter { it.canLead() }.map { it.leadDescriptor() }

internal fun List<TagEntity>.resolveGroup(scope:Long):TagEntity {
    if(scope==CompositeScope.KEY) return compositeDescriptor()
    return checkNotNull(firstOrNull { it.id==CompositeScope.lead(scope) && it.canLead() }) {
        "主导属性已删除、停用或仅作分类"
    }.leadDescriptor()
}
