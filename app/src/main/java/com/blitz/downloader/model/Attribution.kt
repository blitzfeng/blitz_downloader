package com.blitz.downloader.model

data class Contributor(val id: Long, val role: String = "", val percent: Int? = null)

data class Attribution(
    val type: String = "",
    val members: List<Contributor> = emptyList(),
    val source: String = "人工设置",
    val percentSource: String = "",
) {
    val ids get() = members.map { it.id }
    val single get() = members.singleOrNull()?.id?.takeIf { type == SINGLE }
    fun valid(): Boolean {
        if (members.any { it.id<=0 } || ids.distinct().size!=members.size) return false
        return when (type) {
            SINGLE -> members.size==1 && members.first().percent==null
            GROUP -> members.size>=2 && validRoles() && validShares()
            "" -> members.isEmpty()
            else -> false
        }
    }

    fun validRoles() = members.all { it.role.isEmpty() } ||
        (members.all { it.role in setOf(LEAD,SUPPORT) } && members.any { it.role==LEAD })

    fun validShares() = members.all { it.percent==null } ||
        (members.all { (it.percent ?: 0) in 1..100 } && members.sumOf { it.percent ?: 0 }==100)

    fun keep(allowed: Set<Long>): Attribution {
        val kept = members.filter { it.id in allowed }
        if (kept==members && valid()) return this
        if (type!=GROUP || kept.size<2) return Attribution()
        val lead = kept.any { it.role==LEAD }
        return Attribution(GROUP,kept.map { it.copy(percent=null,role=if (lead) it.role else "") },source)
            .takeIf { it.valid() } ?: Attribution()
    }

    fun clearShares() = copy(members=members.map { it.copy(percent=null) },percentSource="")
    fun describe(names: Map<Long,String>): String {
        val joint = members.count { it.role==LEAD }>1
        return when(type) {
            SINGLE -> "单属性 · " + (names[single] ?: "属性已失效")
            GROUP -> "综合审美 · " + members.joinToString("、") {
                (names[it.id] ?: "属性已失效") + when(it.role) {
                    LEAD -> if (joint) "共同主导" else "主导"
                    SUPPORT -> "辅助"
                    else -> ""
                } + (it.percent?.let { n -> " $n%" } ?: "")
            }
            else -> "未指定"
        }
    }

    // 拖动时给其他成员各留一份，再按原份额分配余量。
    fun adjust(id: Long, units: Int): Attribution {
        if (members.size !in 2..20 || id !in ids) return this
        val others = members.filterNot { it.id==id }
        val locked = units.coerceIn(1,20-others.size)
        val extra = 20-locked-others.size
        val weights = others.associate { it.id to (it.percent ?: 1) }
        val total = weights.values.sum()
        fun numerator(key: Long) = weights.getValue(key)*extra
        val left = extra-others.sumOf { numerator(it.id)/total }
        val bonus = weights.keys.sortedWith(compareByDescending<Long> { numerator(it)%total }.thenBy { it }).take(left)
        return copy(members=members.map {
            val n = if (it.id==id) locked else 1+numerator(it.id)/total+(if(it.id in bonus) 1 else 0)
            it.copy(percent=5*n)
        },percentSource="人工设置")
    }

    companion object {
        const val SINGLE = "single"
        const val GROUP = "composite"
        const val LEAD = "lead"
        const val SUPPORT = "support"
        const val AI = "AI 估计"
        fun single(id: Long,source: String="人工设置") = Attribution(SINGLE,listOf(Contributor(id)),source)
    }
}

data class AttributionEdit(
    val value: Attribution? = null,
    val verdict: String = "",
    val revision: Long? = null,
    val remove: Boolean = false,
)

data class AttributionFilter(val type: String?=null, val lead: Long?=null, val includes: Set<Long> = emptySet()) {
    fun matches(a: Attribution) = (type==null || type==a.type) && a.ids.containsAll(includes) &&
        (lead==null || a.members.any { it.id==lead && it.role==Attribution.LEAD })
}
