package com.blitz.downloader.cloud

import java.io.File
import java.util.Calendar
import java.util.TimeZone

// 只允许直接依赖同一库的一份完整副本。保留密文原始路径作为认证数据。
internal data class TagBase(
    val versionId: String, val sequence: Long, val completedAt: Long, val database: Ref, val restore: Ref
) {
    val files get() = listOf(database,restore)
    val name get() = "$sequence-$versionId.json"

    fun check(child: Commit) {
        require(child.scope.database && child.attachments.isEmpty() && child.keyId != null)
        require(safeId.matches(versionId) && versionId != child.versionId && sequence in 1 until child.sequence)
        require(completedAt > 0)
        require(database.path == "versions/$versionId/database.enc" && restore.path == "versions/$versionId/restore.enc")
        files.forEach(Ref::check)
    }

    fun verify(full: Commit, child: Commit) {
        check(child)
        ensure(full.libraryId == child.libraryId && full.keyId == child.keyId && full.scope == child.scope &&
            full.tagBase == null && full.fullBase() == this && full.diagnosticImages == child.diagnosticImages &&
            (full.attachments + full.inheritedAttachments.orEmpty()) == child.inheritedAttachments.orEmpty(),
            "标签增量与完整备份不匹配，请选择其他版本")
    }
}

internal fun Commit.fullBase(): TagBase = tagBase ?: TagBase(versionId,sequence,completedAt,
    requireNotNull(database),requireNotNull(restore))

internal fun startOfDay(ms: Long, zone: TimeZone = TimeZone.getDefault(), daysAgo: Int = 0): Long =
    Calendar.getInstance(zone).apply {
        timeInMillis = ms
        add(Calendar.DAY_OF_MONTH,-daysAgo)
        set(Calendar.HOUR_OF_DAY,0)
        set(Calendar.MINUTE,0)
        set(Calendar.SECOND,0)
        set(Calendar.MILLISECOND,0)
    }.timeInMillis

internal fun Commit.useTagDelta(now: Long, zone: TimeZone = TimeZone.getDefault()) =
    scope.database && startOfDay(fullBase().completedAt,zone) == startOfDay(now,zone)

// 保留 v1 的 WebDAV 对象名。增量的恢复描述使用不同格式，旧客户端整库恢复时会拒绝。
internal data class TagDescriptor(
    val schemaVersion: Int, val libraryId: String, val versionId: String, val scope: Scope,
    val catalog: Ref, val database: Ref, val base: TagBase
) {
    fun check(c: Commit) = ensure(schemaVersion == 2 && libraryId == c.libraryId && versionId == c.versionId &&
        catalog == c.catalog && scope == c.scope && database == c.database && base == c.tagBase,
        "标签增量的恢复描述不匹配")
}

internal fun Publication.original(version: Version): Version {
    val c = version.commit
    val link = c.tagBase ?: return version
    val full = marker(link.name)
    link.verify(full,c)
    return Version(full,version.catalog.copy(versionId = full.versionId))
}

internal fun <T> Publication.privateJson(ref: Ref, key: RecoveryKey, dir: File, type: Class<T>): T {
    val raw = File.createTempFile("old-meta", ".enc",dir)
    val plain = File.createTempFile("old-meta", ".json",dir)
    try {
        raw.outputStream().use { dav.read(base + ref.path,ref.digest,it) }
        key.decrypt(raw,plain,base + ref.path)
        return plain.reader().use { json.fromJson(it,type) }
    } finally { raw.delete(); plain.delete() }
}
