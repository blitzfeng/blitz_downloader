package com.blitz.downloader.probe

import com.google.gson.JsonObject

private fun family(conn: JsonObject) = com.blitz.core.nas.connectionFamily(conn) ?: "未知"

internal class PathStats {
    private var previous = emptyMap<Pair<String,String>,Long>()
    private val totals = mutableMapOf<String,Long>()
    private var first = ""

    fun observe(connections: List<JsonObject>): String {
        val families = connections.map(::family).distinct().sorted().joinToString("+")
        if (first.isEmpty()) first = families
        previous = buildMap {
            for (conn in connections) {
                val id = (conn.get("conn_id") ?: conn.get("connId"))?.asString ?: continue
                val stats = conn.getAsJsonObject("stats") ?: continue
                val rx = (stats.get("rx_bytes") ?: stats.get("rxBytes"))?.asLong ?: continue
                val key = family(conn) to id
                val delta = rx - (previous[key] ?: rx)
                if (delta > 0) totals[key.first] = totals.getOrDefault(key.first,0L) + delta
                put(key,rx)
            }
        }
        val traffic = totals.toSortedMap().entries.joinToString(" / ") {
            "%s %.2f MiB".format(it.key,it.value / 1048576.0)
        }.ifBlank { "待采样" }
        return "首次 $first · 当前 $families · 对端接收增量 $traffic"
    }
}
