package com.blitz.downloader.llm.providers

import com.blitz.downloader.llm.Borderline

internal val reviewLevels = listOf("保守","均衡","敏感")
internal fun relativeScore(value: Int?) = when {
    value == null -> "未评分"
    value !in -3..3 -> "无效分数"
    value > 0 -> "+$value"
    else -> value.toString()
}

internal data class ThresholdGrade(
    val tag: Long, val name: String, val score: Int?, val kind: String, val reason: String,
    val missing: String, val frames: List<Int>, val label: String, val near: Boolean, val dynamic: Boolean,
) {
    fun detail() = "$name · ${relativeScore(score)} · $label"
}

internal data class ThresholdAudit(
    val radius: Int, val suggested: Long?, val grades: List<ThresholdGrade>, val discarded: Int,
    val composite: CompositeResult? = null,
) {
    fun selected() = grades.filter { it.near }.sortedWith(
        compareByDescending<ThresholdGrade> { it.dynamic }.thenByDescending { it.frames.size }.thenBy { it.tag })
    fun queue() = selected().map {
        Borderline(it.tag,it.reason,it.missing,it.frames,it.score,if (it.dynamic) "dynamic" else "manual")
    }
    fun summary(): String {
        val outcome = if(composite?.suggested==true) "综合审美建议夯" else suggested?.let { id -> "建议夯 · " + (grades.find { it.tag==id }?.name ?: "归因不可用") } ?: "未建议夯"
        return "$outcome · ${reviewLevels[radius]} · " + (selected().firstOrNull()?.detail() ?: if(composite?.near(radius)==true) "综合临界" else "未触发临界") +
            if (discarded>0) " · 无效或越界条目 $discarded" else ""
    }
}
