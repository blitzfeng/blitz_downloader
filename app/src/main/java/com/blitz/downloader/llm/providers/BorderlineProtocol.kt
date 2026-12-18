package com.blitz.downloader.llm.providers

import com.blitz.downloader.llm.*
import com.google.gson.JsonParser

internal object BorderlineProtocol {
    fun schema(base: GeminiSchema): GeminiSchema {
        val string = GeminiSchema("STRING")
        val item = mapOf("tagId" to string,"reason" to string,"missing" to string,
            "frames" to GeminiSchema("ARRAY",items=GeminiSchema("INTEGER")))
        val props = base.properties.orEmpty() + ("borderlineThresholds" to GeminiSchema("ARRAY",
            items=GeminiSchema("OBJECT",properties=item,required=item.keys.toList())))
        return GeminiSchema("OBJECT",properties=props,required=props.keys.toList())
    }

    fun parse(text: String): List<Borderline> = runCatching {
        JsonParser.parseString(text).asJsonObject.getAsJsonArray("borderlineThresholds")?.mapNotNull { value ->
            runCatching {
                val obj = value.asJsonObject
                Borderline(obj["tagId"].asString.toLong(),obj["reason"].asString.trim(),obj["missing"].asString.trim(),
                    obj["frames"].asJsonArray.map { it.asString.toInt() })
            }.getOrNull()
        }.orEmpty()
    }.getOrDefault(emptyList())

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
