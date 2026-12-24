package com.blitz.downloader.model

/** 只排序同一主导范围的辅助属性。稳定排序保留原先正反交替的次序。 */
internal object CompositeRanking {
    fun similarity(target:Set<Long>,sample:Set<Long>):Double {
        if(target.isEmpty() || sample.isEmpty()) return 0.0
        if(target==sample) return 2.0
        return target.intersect(sample).size.toDouble() / (target+sample).size
    }

    // 只安排完整的参考对。已有主导优先，未知主导且仅剩一对时优先保留通用。
    fun order(scopes:List<Long>,known:Set<Long>,lead:Long?):List<Long> {
        val specific=scopes.filter { CompositeScope.lead(it)!=null }.sortedBy { CompositeScope.lead(it) }
        val general=scopes.filter { it==CompositeScope.KEY }
        val related=specific.filter { CompositeScope.lead(it) in known }
        val fixed=specific.firstOrNull { lead!=null && CompositeScope.lead(it)==lead }
        return when {
            lead!=null -> listOfNotNull(fixed)+general
            related.size==1 -> related+general
            related.isNotEmpty() -> general+related
            known.isNotEmpty() -> general
            else -> general+specific
        }
    }
}
