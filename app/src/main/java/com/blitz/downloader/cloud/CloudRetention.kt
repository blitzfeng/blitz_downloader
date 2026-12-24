package com.blitz.downloader.cloud

import java.util.TimeZone

internal data class Candidate(val path: String, val bytes: Long, val reason: String)
internal data class RetentionReport(
    val history: List<Candidate>, val incomplete: List<Candidate>,
    val kept: Int, val skipped: Int, val scannedAt: Long
)

private fun Commit.owned() = listOfNotNull(database,restore) + attachments

// 只估算退役旧恢复点后的私有对象。索引、完成标记和所有 media 对象从未加入候选集合。
internal fun retentionReport(
    commits: List<Commit>, library: String, expected: String, entries: Map<String,List<DavChild>>,
    pending: String?, now: Long, zone: TimeZone = TimeZone.getDefault()
): RetentionReport {
    val known = linkedMapOf<String,Commit>()
    val daily = mutableMapOf<Long,Commit>()
    val oldest = startOfDay(now,zone,6)
    commits.forEachIndexed { index,c ->
        c.check()
        ensure(c.libraryId == library && c.versionId !in known && c.sequence == index + 1L &&
            c.parentVersionId == commits.getOrNull(index-1)?.versionId,"历史标记损坏或存在分叉，无法预览")
        c.tagBase?.let { link ->
            val full = known[link.versionId] ?: throw Problem("缺少标签增量对应的完整版本")
            link.verify(full,c)
        }
        for (ref in c.inheritedAttachments.orEmpty()) {
            val owner = known[ref.path.split('/')[1]]
            ensure(owner != null && owner.keyId == c.keyId && ref in owner.attachments,"诊断附件引用不匹配")
        }
        val files = entries[c.versionId].orEmpty().associateBy { it.name }
        for (ref in c.owned() + c.catalog) {
            val actual = files[ref.path.removePrefix("versions/" + c.versionId + "/")]
            ensure(actual != null && !actual.directory && actual.size == ref.size,"已发布版本缺件或大小不符，请先核对网盘")
        }
        known[c.versionId] = c
        val day = startOfDay(c.completedAt,zone)
        if (day >= oldest) daily[day] = c
    }
    ensure(commits.lastOrNull()?.versionId == expected,"网盘版本已变化，请重新核对备份库")
    val keep = daily.values.toMutableSet()
    keep.add(commits.last())
    commits.lastOrNull { it.database != null }?.let(keep::add)
    commits.lastOrNull { it.database != null && it.tagBase == null }?.let(keep::add)
    keep.toList().forEach { it.tagBase?.let { link -> keep.add(known.getValue(link.versionId)) } }
    val protected = keep.flatMap { it.owned() + it.inheritedAttachments.orEmpty() }.mapTo(hashSetOf()) { it.path }
    val history = mutableListOf<Candidate>()
    for (c in commits) {
        for (ref in c.owned()) {
            if (ref.path in protected) continue
            val type = when (ref) {
                c.database -> if (c.tagBase == null) "完整数据库" else "标签增量"
                c.restore -> if (c.tagBase == null) "恢复清单" else "增量描述"
                else -> "诊断密文"
            }
            history += Candidate(ref.path,ref.size,"旧版本 #" + c.sequence + " · " + type)
        }
    }
    val incomplete = mutableListOf<Candidate>()
    val cutoff = now - 7L * 24 * 60 * 60 * 1000
    val privateName = Regex("""database\.enc|restore\.enc|attachments/[a-f0-9-]+\.enc""")
    var skipped = 0
    for ((version,files) in entries) {
        if (version in known) continue
        if (version == pending || !safeId.matches(version) || files.isEmpty() || files.any {
                it.modified == null || it.modified > cutoff ||
                    if (it.directory) it.name != "attachments" else
                        it.size == null || it.size <= 0 || !(it.name == "catalog.json" || privateName.matches(it.name))
            }) {
            skipped++
            continue
        }
        files.filter { !it.directory && privateName.matches(it.name) }.forEach {
            incomplete += Candidate("versions/$version/" + it.name,requireNotNull(it.size),"未完成上传 · 已满七天")
        }
    }
    return RetentionReport(history,incomplete,keep.size,skipped,now)
}

internal fun Publication.retention(
    expected: String, pending: String?, progress: (Int,Int) -> Unit
): RetentionReport {
    fun inventory(path: String) = dav.inventory(base + path).sortedBy { it.name }
    fun markers() = inventory("commits").filter { it.name.endsWith(".json") }
    fun versions() = inventory("versions").filter { it.directory && safeId.matches(it.name) }
    val names = markers()
    val roots = versions()
    val total = names.size + roots.size + 1
    var done = 0
    progress(done,total)
    val commits = names.map { file ->
        ensure(!file.directory,"存在无法识别的完成标记")
        val marker = marker(file.name)
        progress(++done,total)
        marker
    }.sortedBy { it.sequence }
    val published = commits.mapTo(hashSetOf()) { it.versionId }
    val entries = roots.associate { root ->
        val path = "versions/" + root.name
        val files = inventory(path).toMutableList()
        if (files.any { it.directory && it.name == "attachments" }) {
            files += inventory(path + "/attachments").map { it.copy(name = "attachments/" + it.name) }
        }
        // 未发布目录自身的时间也必须可信。新建目录即使含旧文件，也不能算成历史残留。
        if (root.name !in published && (root.modified == null ||
                root.modified > System.currentTimeMillis() - 7L*86400000)) files.clear()
        progress(++done,total)
        root.name to files
    }
    val report = retentionReport(commits,library,expected,entries,pending,System.currentTimeMillis())
    ensure(versions() == roots && markers() == names,"扫描期间网盘发生变化，请重新预览")
    progress(total,total)
    return report
}

internal suspend fun CloudStore.previewRetention(progress: (Int,Int) -> Unit) =
    readOnlyCloud { pub,version ->
        val pending = prefs.getString("version",null)
        pub.retention(version,pending,progress).also {
            ensure(pending == prefs.getString("version",null),"续传任务已变化，请重新预览")
        }
    }
