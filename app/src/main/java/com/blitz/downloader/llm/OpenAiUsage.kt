package com.blitz.downloader.llm

import com.google.gson.JsonObject
import java.util.Locale

data class OpenAiUsage(
    val model: String, val input: Long? = null, val read: Long? = null,
    val write: Long? = null, val output: Long? = null, val tier: String? = null,
) {
    // 仅对已核对的标准档、默认 30 分钟写入给出美元估算。
    val dollars: Double? get() {
        if (tier != "default" || input == null || read == null || write == null || output == null) return null
        val ordinary = input - read - write
        if (ordinary < 0 || input > 272000) return null
        return when (model) {
            "gpt-6.1-terra" -> (ordinary + read * 0.05 + write * 1.25 + output * 5.0) / 1e6
            "gpt-6-astra" -> (ordinary * 10.0 + read + write * 12.5 + output * 50.0) / 1e6
            "gpt-6.3-astra" -> (ordinary * 8.0 + read * 0.4 + write * 10.0 + output * 40.0) / 1e6
            else -> null
        }
    }

    fun describe() = "$model · 输入 ${input ?: "未知"} · 命中 ${read ?: "未知"} · 写入 ${write ?: "未知"} · 输出 ${output ?: "未知"} · 估算 ${price(dollars)}"

    companion object {
        private fun price(value: Double?) = value?.let { String.format(Locale.US, "USD %.6f", it) } ?: "未知"

        fun parse(requested: String, root: JsonObject?): OpenAiUsage {
            fun JsonObject?.number(key: String) = this?.get(key)?.takeIf { it.isJsonPrimitive }
                ?.asString?.toLongOrNull()?.takeIf { it >= 0 }
            fun field(key: String) = root?.get(key)?.takeIf { it.isJsonPrimitive }?.asString
            val usage = root?.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject
            val details = usage?.get("input_tokens_details")?.takeIf { it.isJsonObject }?.asJsonObject
            return OpenAiUsage(field("model") ?: requested, usage.number("input_tokens"), details.number("cached_tokens"),
                details.number("cache_write_tokens"), usage.number("output_tokens"), field("service_tier"))
        }

        fun summary(rows: List<OpenAiUsage>): String {
            if (rows.isEmpty()) return ""
            val valid = rows.filter { it.input != null && it.read != null && it.read <= it.input }
            val total = valid.sumOf { it.input!! }
            val hit = valid.sumOf { it.read!! }
            val pct = if (total == 0L) "未知" else String.format(Locale.US, "%.1f%%", hit * 100.0 / total)
            val costs = rows.mapNotNull { it.dollars }
            val amount = price(costs.takeIf { it.size == rows.size }?.sum())
            return "OpenAI 命中 $pct（$hit/$total）· 已知 ${valid.size}/${rows.size} 次 · 估算 $amount"
        }
    }
}
