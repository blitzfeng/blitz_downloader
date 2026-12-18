package com.blitz.downloader.llm

import com.blitz.downloader.model.ThresholdBasis
import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.model.ThresholdFinding
import com.blitz.downloader.model.ThresholdVerdict
import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal data class TagThresholdRequest(
    val tagName: String,
    val description: String,
    val upperReason: String,
    val lowerReason: String,
    val images: Map<String, List<ImagePart>>,
    val preferenceRule: String? = null,
    val supplementReasons: Map<String, String> = emptyMap(),
    val commonThresholdRules: String? = null,
) {
    val counts = images.mapValues { it.value.size }
    val candidateCodes get() = images.keys - setOf(ThresholdComparison.UPPER, ThresholdComparison.LOWER) - supplementReasons.keys

    init {
        require(ThresholdComparison.UPPER in images && ThresholdComparison.LOWER in images)
        require(supplementReasons.keys.all { ThresholdComparison.isSupplement(it) && counts[it] == 1 })
        require(candidateCodes.size in 1..2 && candidateCodes.all { it.matches(Regex("0[1-9]|1[0-6]")) })
        require(counts.values.all { it in 1..2 } && counts.values.sum() <= ThresholdComparison.MAX_COMPARISON_IMAGES)
    }

    fun prompt(): String = buildString {
        appendLine(ThresholdBasis.GUIDANCE)
        val upper = ThresholdComparison.UPPER_LABEL
        val lower = ThresholdComparison.LOWER_LABEL
        appendLine("对照用户的门槛样例，独立判断每条候选的「$tagName」表现是否达到「夯」门槛。")
        if (description.isNotBlank()) appendLine("标签描述：$description")
        appendLine("「$upper」代表最低可接受水准。${ThresholdBasis.prompt(ThresholdComparison.describeReferences(upperReason))}")
        appendLine("「$lower」代表接近门槛但仍未达标的水准。${ThresholdBasis.prompt(ThresholdComparison.describeReferences(lowerReason))}")
        if (supplementReasons.isNotEmpty()) {
            appendLine("补充样例用于理解不同表现下的同一条门槛。刚达标补充为正例，略低补充为反例。")
            supplementReasons.forEach { (code, reason) ->
                appendLine("「${ThresholdComparison.imageLabel(code)}」的${ThresholdBasis.prompt(ThresholdComparison.describeReferences(reason))}")
            }
        }
        appendLine("先对照两侧的整体表现和用户明确的要求，再找出候选和样例的具体差异。用户列为首要条件的表现低于「$upper」时，其他加分只记录在理由中。")
        if (tagName == "纯欲") {
            appendLine("比较纯欲时，先看面容、眼神和清纯神态，再看穿搭、身材和姿态带出的反差。露肤程度只作为辅助加分。")
        }
        preferenceRule?.let { appendLine("用户已启用的夯偏好规则：$it。以两条样例标定实际门槛。") }
        appendCommonThresholdRules(commonThresholdRules)
        appendLine("逐条判断，同组候选可以同时达标。达到门槛填 reaches_threshold，低于门槛填 below_threshold，画面不足以支持判断填 insufficient_evidence，并指出缺少的证据。")
        appendLine("逐条返回给出的候选编号和简短中文理由。描述参照时直接使用「$upper」和「$lower」，说明候选具体表现在哪方面达到门槛或还有差距。")
        append("帧从 1 编号。frames 引用当前候选，upperFrames 引用「$upper」，lowerFrames 引用「$lower」。没有引用时用空数组。")
    }
}

internal fun StringBuilder.appendCommonThresholdRules(rules: String?) {
    if (rules.isNullOrBlank()) return
    appendLine("【用户设置的通用夯门槛】")
    appendLine("以下条件只用于判断是否达到「夯」。判断达标时须满足通用条件，有该属性的门槛样例时也须达到样例标定的水准。")
    appendLine(rules)
}

internal object TagThresholdProtocol {
    private val frameSchema = mapOf("type" to "array", "items" to mapOf("type" to "integer"))
    private val fields = mapOf(
        "code" to mapOf("type" to "string"),
        "status" to mapOf("type" to "string", "enum" to ThresholdVerdict.entries.map { it.wire }),
        "reason" to mapOf("type" to "string"),
        "frames" to frameSchema,
        "upperFrames" to frameSchema,
        "lowerFrames" to frameSchema,
    )
    val schema: Map<String, Any> = objectSchema(
        mapOf("items" to mapOf("type" to "array", "items" to objectSchema(fields))),
    )

    private fun objectSchema(fields: Map<String, Any>): Map<String, Any> = mapOf(
        "type" to "object",
        "properties" to fields,
        "required" to fields.keys.toList(),
        "additionalProperties" to false,
    )

    fun parse(text: String, request: TagThresholdRequest): List<ThresholdFinding> {
        val rows = JsonParser.parseString(text).asJsonObject.getAsJsonArray("items")
        val expected = request.candidateCodes
        val results = rows.map { node ->
            val row = node.asJsonObject
            val code = row.getAsJsonPrimitive("code").also { require(it.isString) }.asString
            require(code in expected)
            val verdict = ThresholdVerdict.entries.single { it.wire == row.get("status").asString }
            val reason = row.getAsJsonPrimitive("reason").also { require(it.isString) }.asString.trim()
            require(reason.isNotEmpty())
            val frames = row.frames("frames", request.counts.getValue(code))
            require(frames.isNotEmpty() || verdict == ThresholdVerdict.INSUFFICIENT)
            ThresholdFinding(
                code, verdict, ThresholdComparison.describeReferences(reason), frames,
                row.frames("upperFrames", request.counts.getValue(ThresholdComparison.UPPER)),
                row.frames("lowerFrames", request.counts.getValue(ThresholdComparison.LOWER)),
            )
        }
        require(results.size == expected.size && results.map { it.code }.toSet() == expected)
        return results
    }

    private fun JsonObject.frames(field: String, limit: Int): List<Int> {
        val values = getAsJsonArray(field).map {
            val primitive = it.asJsonPrimitive
            require(primitive.isNumber)
            val index = primitive.asString.toInt()
            require(index in 1..limit)
            index
        }
        require(values.distinct().size == values.size)
        return values
    }
}
