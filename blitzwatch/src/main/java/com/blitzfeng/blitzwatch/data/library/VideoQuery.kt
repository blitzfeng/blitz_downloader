package com.blitzfeng.blitzwatch.data.library

import androidx.sqlite.db.SimpleSQLiteQuery
import java.util.Collections

internal enum class Watched { ANY, SEEN, UNSEEN }
internal enum class Facet { AUTHOR, TAG }

internal class TagKeys(keys: Iterable<String> = emptyList()) : AbstractSet<String>() {
    private val keys = Collections.unmodifiableSet(keys.toCollection(linkedSetOf()))
    override val size get() = keys.size
    override fun iterator() = keys.iterator()
    override fun contains(element: String) = keys.contains(element)
}

internal data class VideoQuery(
    val author: String? = null,
    val tags: TagKeys = TagKeys(),
    val anyTag: Boolean = false,
    val keyword: String = "",
    val liked: Boolean = false,
    val collected: Boolean = false,
    val watched: Watched = Watched.ANY,
    val order: VideoOrder = VideoOrder.DOWNLOADED,
    val playlist: String? = null,
    val manual: Boolean = true,
) {
    val filtered get() = author != null || tags.isNotEmpty() || keyword.isNotBlank() ||
        liked || collected || watched != Watched.ANY || (playlist != null && !manual)
    fun toggle(key: String) = copy(tags = TagKeys(if (key in tags) tags - key else tags + key))
    fun without(facet: Facet) = when (facet) {
        Facet.AUTHOR -> copy(author = null)
        Facet.TAG -> copy(tags = TagKeys(), anyTag = false)
    }
}

internal data class Candidate(val key: String, val name: String, val count: Int)

// 只有固定列名和运算符参与拼接。每项约束都在作品层判断，避免多标签联接造成重复。
@OptIn(ExperimentalStdlibApi::class)
internal class VideoSql(private val id: String, query: VideoQuery) {
    private val args = mutableListOf<Any>(id)
    private val column = query.order.column
    private val value = if (query.playlist != null && query.manual) "-i.ordinal" else "v.$column"
    private val order = "ORDER BY $value DESC, v.videoId DESC"
    private val from = buildString {
        append("FROM videos v JOIN authors a USING(localId, authorKey)")
        if (query.playlist != null) append(" JOIN playlist_items i USING(localId, videoId)")
        append(" WHERE v.localId = ? AND v.available = 1")
        query.playlist?.let {
            append(" AND NOT EXISTS (SELECT 1 FROM SyncPosition s WHERE s.localId=i.localId AND s.isolated=1)")
            append(" AND i.playlistId = ? AND i.ordinal IS NOT NULL")
            append(" AND EXISTS (SELECT 1 FROM playlists p WHERE p.localId=i.localId AND p.playlistId=i.playlistId AND p.activeName IS NOT NULL)")
            args.add(it)
        }
        query.author?.let {
            append(" AND v.authorKey = ?")
            args.add(it)
        }
        val keyword = query.keyword.trim()
        if (keyword.isNotEmpty()) {
            append(" AND (instr(lower(v.title),lower(?)) > 0 OR instr(lower(a.name),lower(?)) > 0)")
            args.add(keyword)
            args.add(keyword)
        }
        if (query.liked) append(" AND v.liked = 1")
        if (query.collected) append(" AND v.collected = 1")
        if (query.watched != Watched.ANY) {
            append(if (query.watched == Watched.SEEN) " AND " else " AND NOT ")
            append("EXISTS (SELECT 1 FROM watched_videos w WHERE w.localId = v.localId AND w.videoId = v.videoId)")
        }
        if (query.tags.isNotEmpty()) {
            append(if (query.anyTag) " AND EXISTS (SELECT 1" else " AND (SELECT count(*)")
            append(" FROM video_tags t WHERE t.localId = v.localId AND t.videoId = v.videoId AND ")
            if (query.tags.size <= 900) {
                append(query.tags.joinToString(",", "t.tagKey IN (", ")") { "?" })
                args.addAll(query.tags)
            } else {
                // 兼容旧版 SQLite 的 999 个绑定参数上限。十六进制编码使分隔符不可能出现在键内。
                append("instr(?, ',' || hex(t.tagKey) || ',') > 0")
                args.add(query.tags.joinToString(",", ",", ",") { it.toByteArray().toHexString().uppercase() })
            }
            append(")")
            if (!query.anyTag) {
                append(" = ?")
                args.add(query.tags.size)
            }
        }
    }

    private fun bind(sql: String, vararg extra: Any) = SimpleSQLiteQuery(sql, (args + extra).toTypedArray())

    fun count() = bind("SELECT count(*) $from")
    fun ids() = bind("SELECT v.videoId $from $order")
    fun suggestions() = bind("SELECT a.name $from GROUP BY a.name ORDER BY count(*) DESC, a.name")
    fun page(offset: Int, limit: Int) = bind("SELECT v.* $from $order LIMIT ? OFFSET ?", limit, offset)

    fun cards(offset: Int, limit: Int) = bind("""
        SELECT p.*, c.path AS cover_path, c.sha256 AS cover_sha256, c.size AS cover_size
        FROM (SELECT v.localId, v.videoId, a.name AS author, v.title AS description,
              v.publishedAtSec, $value AS sortKey $from $order LIMIT ? OFFSET ?) p
        LEFT JOIN media_assets c ON c.localId = p.localId AND c.videoId = p.videoId AND c.role = 'cover'
        ORDER BY p.sortKey DESC, p.videoId DESC
    """, limit, offset)

    // 旧系统不依赖窗口函数。IS 让空值同样能按字符串 ID 分出先后。
    fun rank(video: String) = bind("""
        WITH hits AS (SELECT v.videoId, $value AS value $from)
        SELECT (SELECT count(*) FROM hits h WHERE h.value > x.value
            OR (h.value IS NOT NULL AND x.value IS NULL)
            OR (h.value IS x.value AND h.videoId > x.videoId))
        FROM hits x WHERE x.videoId = ?
    """, video)

    // 排除自身类别后统计。保留受其他条件影响为零的有效选项，便于继续调整或取消选择。
    fun candidates(facet: Facet): SimpleSQLiteQuery {
        val author = facet == Facet.AUTHOR
        val key = if (author) "authorKey" else "tagKey"
        val table = if (author) "authors" else "tags"
        val links = if (author) "" else "JOIN video_tags USING(localId,videoId)"
        return bind("""
            WITH hits AS (SELECT v.localId, v.videoId, v.authorKey $from),
            counts AS (SELECT $key, count(*) AS n FROM hits $links GROUP BY $key)
            SELECT d.$key AS key, d.name, coalesce(c.n, 0) AS count
            FROM $table d LEFT JOIN counts c ON d.$key = c.$key
            WHERE d.localId = ? AND d.$key IN
                (SELECT $key FROM videos $links WHERE localId = ? AND available = 1)
            ORDER BY count DESC, d.name, d.$key
        """, id, id)
    }
}
