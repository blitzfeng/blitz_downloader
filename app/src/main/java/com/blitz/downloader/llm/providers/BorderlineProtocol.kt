package com.blitz.downloader.llm.providers

import com.blitz.downloader.llm.*
import com.google.gson.JsonParser

internal object BorderlineProtocol {
    fun schema(base: GeminiSchema): GeminiSchema {
        val string = GeminiSchema("STRING")
        val item = mapOf("tagId" to string,"reason" to string,"missing" to string,
            "frames" to GeminiSchema("ARRAY",items=GeminiSchema("INTEGER")),
            "score" to GeminiSchema("INTEGER"),
            "kind" to GeminiSchema("STRING",enumValues=listOf("dynamic","aesthetic","clear","unknown")))
        val props = base.properties.orEmpty() + ("borderlineThresholds" to GeminiSchema("ARRAY",
            items=GeminiSchema("OBJECT",properties=item,required=item.keys.toList())))
        return GeminiSchema("OBJECT",properties=props,required=props.keys.toList())
    }

    fun parse(text: String): List<Borderline> = runCatching {
        JsonParser.parseString(text).asJsonObject.getAsJsonArray("borderlineThresholds")?.mapNotNull { value ->
            runCatching {
                val obj = value.asJsonObject
                val old = !obj.has("score") && !obj.has("kind")
                Borderline(obj["tagId"].asString.toLong(),obj["reason"].asString.trim().take(300),
                    obj["missing"].asString.trim().take(300),obj["frames"].asJsonArray.map { it.asString.toInt() },
                    if (old) null else obj["score"].asString.toInt(),if (old) "legacy" else obj["kind"].asString)
            }.getOrElse { Borderline(-1,"","",emptyList(),kind="invalid") }
        }.orEmpty()
    }.getOrDefault(emptyList())

    fun evaluate(items: List<Borderline>, groups: Map<Long,String>, modifier: Long, existing: Set<Long>,
                 candidates: List<TagCandidate>, lastFrame: Int, radius: Int): ThresholdAudit {
        val suggested = candidates.firstOrNull { it.tagId == modifier }
        val keep = existing.minus(candidates.flatMap { it.replacesTagIds }.toSet()) + candidates.map { it.tagId }
        val width = radius.coerceIn(0,2)
        val checks = mutableListOf<ThresholdGrade>()
        val legacy = choose(items.filter { it.kind=="legacy" && it.score==null },groups.keys,modifier,existing,candidates,lastFrame)
        for ((id,name) in groups) {
            val rows = items.filter { it.tagId==id }
            val old = legacy.firstOrNull { it.tagId==id }
            val row = old ?: rows.firstOrNull()
            val score = row?.score
            val reason = when {
                id !in keep -> "普通属性未保留"
                modifier in existing -> "已有夯"
                row == null -> "模型未返回该组评分"
                rows.size > 1 && old == null -> "重复评分"
                row.kind == "unknown" -> "画面依据不足"
                old == null && (score == null || score !in -3..3 || row.kind !in setOf("dynamic","aesthetic","clear")) -> "评分或类型无效"
                row.reason.isBlank() || row.frames.isEmpty() || row.frames.any { it !in 0..lastFrame } -> "缺少理由或帧号无效"
                suggested != null && suggested.thresholdTagId != id -> "非本次夯归因"
                score != null && score !in -width..width -> "超出临界范围"
                else -> ""
            }
            val dynamicCheck = (old!=null || row?.kind=="dynamic") && row!=null &&
                row.missing.length>=4 && row.missing !in setOf("没有疑点","无需核实","无需复核","证据不足") &&
                !insufficient.containsMatchIn(row.missing)
            val label = when {
                reason.isNotEmpty() -> reason
                dynamicCheck -> "动态临界"
                row?.kind=="aesthetic" -> "审美临界"
                row?.kind=="dynamic" -> "动态疑点不具体，人工判断"
                else -> "分数临界，人工判断"
            }
            checks += ThresholdGrade(id,name,row?.takeUnless { it.kind=="unknown" }?.score,
                row?.kind.orEmpty(),row?.reason.orEmpty(),row?.missing.orEmpty(),row?.frames.orEmpty().distinct(),
                label,reason.isEmpty(),reason.isEmpty() && dynamicCheck)
        }
        return ThresholdAudit(width,suggested?.thresholdTagId,checks,items.count { it.tagId !in groups })
    }

    private val dynamic = Regex("持续|动作|动态|连贯|连续|变化|时长|幅度|过渡|节奏|移动|转身|运动|过程|前后|速度|转场|保持|稳定性")
    private val insufficient = Regex("明显达标|明显.*低于|明确.*未达标|关键画面全缺|完全不可见|没有.*动态疑点|无动态疑点|置信度低$|^低置信度$")
    fun choose(items: List<Borderline>, eligible: Set<Long>, modifier: Long, existing: Set<Long>,
               candidates: List<TagCandidate>, lastFrame: Int): List<Borderline> {
        if (modifier in existing || candidates.any { it.tagId==modifier || (it.thresholdTagId ?: 0)>0 }) return emptyList()
        val keep = (existing - candidates.flatMap { it.replacesTagIds }.toSet()) + candidates.map { it.tagId }
        return items.filter { row ->
            row.tagId in eligible && row.tagId in keep && row.frames.isNotEmpty() &&
                row.frames.all { it in 0..lastFrame } && row.reason.isNotBlank() &&
                !insufficient.containsMatchIn(row.reason) && !insufficient.containsMatchIn(row.missing) &&
                dynamic.containsMatchIn(row.missing) && row.missing.length >= 4
        }.groupBy { it.tagId }.map { (_,rows) ->
            rows.first().copy(frames=rows.flatMap { it.frames }.distinct().sorted(),
                reason=rows.map { it.reason }.distinct().joinToString("，").take(300),
                missing=rows.map { it.missing }.distinct().joinToString("，").take(300))
        }.sortedWith(compareByDescending<Borderline> { it.frames.size }.thenBy { it.tagId })
    }
}
