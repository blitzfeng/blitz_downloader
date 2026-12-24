package com.blitz.downloader.cloud

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.blitz.downloader.data.db.TagEntity
import java.io.File

internal data class WorkTags(val names: List<String>, val edits: Int)
internal data class TagInput(val base: TagBase, val previous: TagPatch?)

// 整个名册保留层级和开关。作品只记录自完整基线后发生变动的最终集合，空集合表示清空。
internal data class TagPatch(
    val format: Int, val tags: List<TagEntity>, val retired: List<Long>, val changes: Map<String,WorkTags>
) {
    fun check(catalog: Catalog) {
        require(format == 1 && tags.distinctBy { it.tagName }.size == tags.size)
        val active = tags.map { it.id }.filter { it > 0 }
        require(active.distinct().size == active.size && retired.none { it in active })
        val byName = tags.associateBy { it.tagName }
        val works = catalog.items.associateBy { it.id }
        changes.forEach { (id,value) ->
            val item = works.getValue(id)
            require(value.edits >= 0 && value.names.distinct().size == value.names.size)
            require(value.names.map { tagKey(it,byName[it]?.id) }.sorted() == item.tagKeys.sorted())
        }
    }
}

internal fun tagKey(name: String, id: Long?) = if (id != null && id > 0) "t$id" else "legacy" + hash(name)

internal fun Publication.tagInput(old: Version, key: RecoveryKey, dir: File): TagInput {
    val c = old.commit
    ensure(c.keyId == key.keyId,"标签增量的恢复密钥不匹配")
    val base = c.fullBase()
    if (c.tagBase == null) return TagInput(base,null)
    privateJson(requireNotNull(c.restore),key,dir,TagDescriptor::class.java).check(c)
    val last = privateJson(requireNotNull(c.database),key,dir,TagPatch::class.java)
    last.check(old.catalog)
    return TagInput(base,last)
}

private fun Cursor.flag(column: String) = num(column) != 0L
private fun <T> Cursor.values(read: Cursor.() -> T) = use { buildList { while (moveToNext()) add(read()) } }

internal fun tagPlan(
    parent: Catalog, input: TagInput?, patchFile: File, clean: (String) -> String,
    query: (String) -> Cursor
): Plan {
    val tags = query("SELECT * FROM tags ORDER BY tagName").values {
        TagEntity(str("tagName"),num("sortOrder").toInt(),str("parentTagName"),num("id"),
            str("description"),str("collectFolderNames"),flag("enableAi"),flag("isExclusive"),flag("categoryOnly"),
            flag("aiFrequencyEnabled"),flag("preferFrequentChildren"))
    }
    val ids = tags.associate { it.tagName to it.id }
    val works = query("SELECT awemeId,id,createdAtMillis,mediaType,tagEditCount FROM downloaded_videos").values {
        val raw = getString(0)
        val work = if (getString(3) == "video") videoKey(raw,getLong(1),getLong(2)) else raw
        work to (raw to getInt(4))
    }
    val lookup = works.toMap()
    ensure(lookup.size == works.size,"作品编号重复，请核对记录")
    val names = query("SELECT awemeId,tagName FROM video_tags ORDER BY awemeId,tagName").values {
        getString(0) to getString(1)
    }.groupBy({ it.first },{ it.second })
    val old = parent.tags.associateBy { it.key }
    val labels = LinkedHashMap(old)
    val changes = input?.previous?.changes.orEmpty().toMutableMap()
    val items = parent.items.map { item ->
        val (raw,count) = lookup[item.id] ?: return@map item
        val selected = names[raw].orEmpty()
        val keys = selected.map { name ->
            val key = tagKey(name,ids[name])
            labels[key] = Label(key,clean(name))
            key
        }
        if (input != null && (item.id in changes || keys.toSet() != item.tagKeys.toSet() ||
                keys.any { old[it] != labels[it] })) {
            changes[item.id] = WorkTags(selected,count)
        }
        item.copy(tagKeys = if (keys.toSet() == item.tagKeys.toSet()) item.tagKeys else keys)
    }
    val catalog = parent.copy(versionId = id(), tags = labels.values.toList(), items = items)
    catalog.check()
    if (input != null) {
        val retired = query("SELECT id FROM retired_tag ORDER BY id").values { getLong(0) }
        val patch = TagPatch(1,tags,retired,changes)
        patch.check(catalog)
        patchFile.writer().use { json.toJson(patch,it) }
    }
    return Plan(catalog,emptyMap(),patchFile.takeIf { input != null },emptyList(),emptyList(),emptyList(),
        tagsOnly = true,tagBase = input?.base)
}

// 所有写入只在已验证的私有暂存副本内进行。作品编号反查原键，不能把本地生成的编号写回业务库。
internal fun TagPatch.applyTo(file: File, catalog: Catalog) {
    check(catalog)
    SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
        val keys = db.rows("SELECT awemeId,id,createdAtMillis,mediaType FROM downloaded_videos") {
            val raw = getString(0)
            (if (getString(3) == "video") videoKey(raw,getLong(1),getLong(2)) else raw) to raw
        }.toMap()
        db.setForeignKeyConstraintsEnabled(true)
        db.beginTransaction()
        try {
            db.delete("tags",null,null)
            for (t in tags) {
                fun bool(v: Boolean) = if (v) 1 else 0
                db.execSQL("""INSERT INTO tags(tagName,sortOrder,parentTagName,id,description,collectFolderNames,
                    enableAi,isExclusive,categoryOnly,aiFrequencyEnabled,preferFrequentChildren)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                    arrayOf(t.tagName,t.sortOrder,t.parentTagName,t.id,t.description,t.collectFolderNames,
                        bool(t.enableAi),bool(t.isExclusive),bool(t.categoryOnly),bool(t.aiFrequencyEnabled),
                        bool(t.preferFrequentChildren)))
            }
            if (db.version >= 46) {
                for (tag in retired) db.execSQL("INSERT OR IGNORE INTO retired_tag(id) VALUES(?)",arrayOf(tag))
            }
            for ((work,value) in changes) {
                val raw = keys[work] ?: throw Problem("标签对应作品不在基线中，请重新备份完整数据库")
                db.delete("video_tags","awemeId=?",arrayOf(raw))
                value.names.forEach { name ->
                    db.execSQL("INSERT INTO video_tags(awemeId,tagName) VALUES(?,?)",arrayOf(raw,name))
                }
                db.execSQL("UPDATE downloaded_videos SET tagEditCount=? WHERE awemeId=?",arrayOf(value.edits,raw))
            }
            db.delete("author_tag_frequency",null,null)
            db.execSQL("""INSERT INTO author_tag_frequency(secUserId,tagName,count)
                SELECT d.videoAuthorSecUserId,t.tagName,COUNT(*) FROM downloaded_videos d
                JOIN video_tags t ON d.awemeId=t.awemeId WHERE d.videoAuthorSecUserId!=''
                GROUP BY d.videoAuthorSecUserId,t.tagName""")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    file.verifyCloudDatabase()
}
