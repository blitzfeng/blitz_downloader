package com.blitz.downloader.data

import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.providers.ThresholdAudit
import com.blitz.downloader.model.PreferenceJson
import java.util.Locale

internal data class ThresholdChoice(
    val positive: Long? = null, val below: List<Long> = emptyList(),
    val accepted: Boolean = positive != null, val declined: Boolean = false,
) {
    fun decision(tag: Long) = when {
        positive == tag -> "达标"
        tag in below -> "略低"
        else -> "跳过"
    }
}

// 在原标签写事务内记录。取消勾选可用于采纳统计，但不自动转成学习反例。
internal suspend fun AppDatabase.saveThresholdChoice(id: Long, choice: ThresholdChoice?) {
    videoAiAnalysisDao().recordChoice(id,choice?.let { PreferenceJson.encode(it) })
    val dao = thresholdVideoDao()
    dao.get(id)?.takeIf { it.tagId>0 }?.let { dao.decide(id,choice?.decision(it.tagId).orEmpty()) }
}

internal data class ThresholdAuditSample(val id: Long,val audit: ThresholdAudit,val choice: ThresholdChoice?) {
    companion object {
        fun read(row: ThresholdRecord): ThresholdAuditSample? {
            val audit = PreferenceJson.decode<ThresholdAudit>(row.thresholdAudit ?: return null) ?: return null
            return ThresholdAuditSample(row.id,audit,row.thresholdChoice?.let { PreferenceJson.decode<ThresholdChoice>(it) })
        }
    }
}

internal fun thresholdStats(samples: List<ThresholdAuditSample>, checks: List<ThresholdVideoCheck>): List<String> {
    if (samples.isEmpty()) return listOf("尚无新版评分记录。旧初判不补分。")
    fun ratio(n: Int,d: Int) = if (d==0) "暂无样本" else "$n/$d（${100L*n/d}%）"
    val byId = checks.associateBy { it.analysisId }
    val suggested = samples.filter { it.audit.suggested!=null || it.audit.composite?.suggested==true }
    val judged = suggested.mapNotNull { it.choice }.filter { it.accepted || it.declined || it.below.isNotEmpty() }
    val near = samples.filter { it.audit.selected().isNotEmpty() }
    val overallOnly = samples.count { it.audit.selected().isEmpty() &&
        it.audit.composite?.let { c -> c.mode==2 && c.near(it.audit.radius) }==true }
    val reviews = near.mapNotNull { s -> byId[s.id]?.let { s to it } }
    val valid = setOf("达标","略低")
    val compared = reviews.filter { it.second.verdict in valid }
    val agreed = compared.filter { it.second.decision in valid }
    val billable = reviews.map { it.second }.filter { it.reserved }
    val amounts = billable.mapNotNull {
        Regex("USD ([0-9.]+)").find(it.metrics)?.groupValues?.get(1)?.toDoubleOrNull()
    }
    return buildList {
        add("最近 ${samples.size} 次有门槛资料的 OpenAI 初判，按分析次数统计。未评分不当作零分。")
        add("建议夯 ${ratio(suggested.size,samples.size)} · 临界 ${ratio(near.size+overallOnly,samples.size)}")
        add("建议后明确处理 ${judged.size} 次 · 保留 ${ratio(judged.count { it.accepted },judged.size)} · 取消 ${ratio(judged.count { !it.accepted },judged.size)}")
        add("跳过、未确认不计入保留率。取消不等于误判。")
        add("仅综合临界 $overallOnly · 动态临界 ${near.count { it.audit.selected().first().dynamic }} · 审美临界 ${near.count { it.audit.selected().first().kind=="aesthetic" }} · 其余分数临界 ${near.count { !it.audit.selected().first().dynamic && it.audit.selected().first().kind!="aesthetic" }}")
        val changes = compared.count { (s,row) -> (s.audit.suggested==row.tagId) != (row.verdict=="达标") }
        add("AI 复核改变初判 ${ratio(changes,compared.size)} · 与人工一致 ${ratio(agreed.count { it.second.verdict==it.second.decision },agreed.size)}")
        add("仅比较同一归因的明确结论。初判未建议按未通过计。")
        if (billable.isNotEmpty()) add("复核增量 · ${if (amounts.isEmpty()) "费用未知" else String.format(Locale.US,"已知约 USD %.6f",amounts.sum())} · ${amounts.size}/${billable.size} 条占额记录可估算")
        val ids = samples.flatMap { it.audit.grades }.associate { it.tag to it.name }
        ids.forEach { (tag,name) ->
            val positives = suggested.filter { it.audit.suggested==tag }
            val explicit = positives.filter { it.choice?.decision(tag) in valid }
            val below = explicit.count { it.choice?.decision(tag)=="略低" }
            val missed = samples.count { it.audit.suggested!=tag && it.choice?.positive==tag }
            val border = near.count { it.audit.selected().first().tag==tag }
            if (positives.isNotEmpty() || missed+border>0)
                add("$name · 建议 ${positives.size} · 临界 $border · 明确改为略低 ${ratio(below,explicit.size)} · 人工补选或改归因 $missed")
        }
    }
}
