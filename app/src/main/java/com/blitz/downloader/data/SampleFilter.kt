package com.blitz.downloader.data

import androidx.sqlite.db.SimpleSQLiteQuery
import com.blitz.downloader.model.ThresholdComparison
import com.blitz.downloader.model.filter.TagQuery
import com.blitz.downloader.model.filter.TagQueryOp

internal const val SAMPLE_PAGE_SIZE = 30

internal data class SampleCursor(val created: Long, val row: Long)
internal data class SamplePage(val items: List<ThresholdVideo>, val next: SampleCursor?)
internal data class SampleRules(val query: TagQuery = TagQuery(), val excludeChildren: Boolean = false)

internal data class SampleFilter(
    val ordinaryTag: String? = null,
    val needsModifier: Boolean? = null,
    val reserved: Set<String> = emptySet(),
    val keyword: String = "",
    val rules: SampleRules = SampleRules(),
    val sameTags: List<String> = emptyList(),
) {
    // 按下载时间和行号稳定翻页。所有用户输入均通过绑定参数传入。
    fun sql(after: SampleCursor?): SimpleSQLiteQuery {
        val args = mutableListOf<Any>()
        val conditions = mutableListOf("v.mediaType = 'video'")
        fun has(tag: String): String {
            args.add(tag)
            return "EXISTS (SELECT 1 FROM video_tags t WHERE t.awemeId=v.awemeId AND t.tagName=?)"
        }
        ordinaryTag?.let { conditions.add(has(it)) }
        needsModifier?.let { conditions.add((if (it) "" else "NOT ") + has(ThresholdComparison.MODIFIER)) }
        val query = rules.query
        if (query.isActive) {
            // 与管理页 TagQuery.evaluate 一致，按行从左到右计算。或条件不能越过入口限制。
            var expression = has(query.base)
            for (rule in query.rules) {
                if (rule.tag.isBlank()) continue
                val op = when (rule.op) {
                    TagQueryOp.AND -> "AND"
                    TagQueryOp.OR -> "OR"
                    TagQueryOp.NOT -> "AND NOT"
                }
                expression = "($expression $op ${has(rule.tag)})"
            }
            conditions.add(expression)
            if (rules.excludeChildren) {
                conditions.add("""v.awemeId NOT IN (
                    WITH RECURSIVE children(name) AS (
                        SELECT tagName FROM tags WHERE parentTagName=?
                        UNION SELECT t.tagName FROM tags t JOIN children c ON t.parentTagName=c.name
                    ) SELECT awemeId FROM video_tags WHERE tagName IN (SELECT name FROM children)
                )""")
                args.add(query.base)
            }
        }
        if (sameTags.isNotEmpty()) {
            val names = sameTags.distinct()
            val marks = names.joinToString(",") { "?" }
            conditions.add("""(SELECT COUNT(*) FROM video_tags t WHERE t.awemeId=v.awemeId AND t.tagName<>?)=?
                AND (SELECT COUNT(*) FROM video_tags t WHERE t.awemeId=v.awemeId AND t.tagName IN ($marks))=?""")
            args.add(ThresholdComparison.MODIFIER)
            args.add(names.size)
            args.addAll(names)
            args.add(names.size)
        }
        val term = keyword.trim()
        if (term.isNotEmpty()) {
            conditions.add("""(instr(lower(CASE WHEN trim(v.`desc`)='' THEN v.userName ELSE v.`desc` END),lower(?))>0
                OR instr(v.awemeId,?)>0 OR EXISTS (SELECT 1 FROM video_tags t
                WHERE t.awemeId=v.awemeId AND instr(lower(t.tagName),lower(?))>0))""")
            repeat(3) { args.add(term) }
        }
        if (after != null) {
            conditions.add("(v.createdAtMillis<? OR (v.createdAtMillis=? AND v.id<?))")
            args.add(after.created)
            args.add(after.created)
            args.add(after.row)
        }
        return SimpleSQLiteQuery("SELECT v.* FROM downloaded_videos v WHERE " + conditions.joinToString(" AND ") +
            " ORDER BY v.createdAtMillis DESC, v.id DESC LIMIT ${SAMPLE_PAGE_SIZE + 1}", args.toTypedArray())
    }
}
