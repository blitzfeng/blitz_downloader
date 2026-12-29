package com.blitz.downloader.cloud

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.RecoveryMediaAccess
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.model.RecoveryNames
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

// 空编号历史行沿用业务库原键，使用随数据库副本持久化的行号和创建时间形成内部编号。
internal fun videoKey(work: String, row: Long, created: Long): String {
    if (work.isNotBlank()) return work
    require(row > 0)
    return "local-row-" + UUID.nameUUIDFromBytes("blitz-video:$row:$created".toByteArray())
}

internal const val CLOUD_SOURCE = "blitz-cloud:"
internal val DownloadedVideoEntity.videoKey get() = videoKey(awemeId, id, createdAtMillis)
internal val DownloadedVideoEntity.videoPath get() = RecoveryNames.logical(filePath)

internal data class VideoLink(
    val work: String, val target: String, val version: String, val video: Member,
    val path: String, val cover: String, val released: Boolean
) {
    fun remote(config: Config): String {
        ensure(target == config.destination && safeId.matches(config.library), "请连接释放时使用的网盘账号和备份库")
        video.check()
        require(video.role == "video")
        return "v1/${config.library}/${video.path}"
    }
}

enum class VideoPlace(val label: String) {
    LOCAL("仅本地"), BACKED("已备份"), CLOUD("仅云端"), PENDING("待核对")
}

// 直接文件访问时逐个核对路径，避免对每条已释放记录重复遍历整个 videos 目录。
internal fun RecoveryMediaAccess.releasedVideoMissing(path: String): Boolean {
    if (!canUseFile()) return definitelyMissing(path)
    val file = local(path)
    if (file.parentFile?.canRead() != true) return false
    return try {
        Os.lstat(file.path)
        false
    } catch (e: android.system.ErrnoException) { e.errno == OsConstants.ENOENT }
}

internal fun fileIdentity(access: RecoveryMediaAccess, path: String, stableOnly: Boolean = true): String? {
    if (!access.canUseFile()) return null
    return try { fileIdentity(access.local(path),stableOnly) } catch (_: Exception) { null }
}

internal fun fileIdentity(file: java.io.File, stableOnly: Boolean = true): String? {
    return try {
        val s = Os.lstat(file.path)
        if (!OsConstants.S_ISREG(s.st_mode) || s.st_size <= 0 || s.st_nlink != 1L || !file.canRead()) return null
        // 某些文件系统只能提供秒级时间。写入这一秒内不跨扫描复用。
        if (stableOnly && maxOf(s.st_mtime, s.st_ctime) >= System.currentTimeMillis() / 1000) return null
        listOf(file.path, s.st_dev, s.st_ino, s.st_size, file.lastModified(), s.st_ctime).joinToString("|")
    } catch (_: Exception) { null }
}

/** 设备专用的加速信息与释放凭据，不随业务数据库上传或迁往其他设备。 */
internal data class VideoScan(val target: String, val version: String, val pending: Set<String>)

internal class VideoIndex(
    private val app: BlitzApp,
    val backupTarget: BackupTarget,
    val revision: MutableStateFlow<Long> = MutableStateFlow(0L),
) {
    val history by lazy { VideoHistory(app,this) }
    private var scanned: VideoScan? = null
    private val prefs by lazy { app.getSharedPreferences(backupTarget.queue,0) }
    private val db by lazy {
        val file = if (backupTarget == BackupTarget.VPS) "video-index.db" else "home-video-index.db"
        SQLiteDatabase.openOrCreateDatabase(app.noBackupFilesDir.resolve(file), null).apply {
            execSQL("CREATE TABLE IF NOT EXISTS stamps (slot TEXT PRIMARY KEY, stamp TEXT, size INTEGER, sha TEXT)")
            execSQL("CREATE TABLE IF NOT EXISTS links (work TEXT PRIMARY KEY, value TEXT NOT NULL)")
            execSQL("CREATE TABLE IF NOT EXISTS scan (id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
        }
    }
    fun changed() {
        history.progress.value = HistoryProgress()
        revision.update { it + 1 }
    }

    fun digest(slot: String, stamp: String): Digest? =
        db.rawQuery("SELECT size,sha FROM stamps WHERE slot=? AND stamp=?", arrayOf(slot,stamp)).use {
            if (it.moveToFirst()) Digest(it.getLong(0), it.getString(1)) else null
        }

    fun remember(slot: String, stamp: String, digest: Digest) {
        db.replaceOrThrow("stamps", null, ContentValues().apply {
            put("slot",slot); put("stamp",stamp); put("size",digest.size); put("sha",digest.sha256)
        })
    }

    fun get(work: String): VideoLink? =
        db.rawQuery("SELECT value FROM links WHERE work=?", arrayOf(work)).use {
            if (it.moveToFirst()) json.fromJson(it.getString(0), VideoLink::class.java) else null
        }

    fun link(row: DownloadedVideoEntity): VideoLink? =
        if (row.mediaType != "video") null else get(row.videoKey)?.takeIf { it.path == row.videoPath }

    // 空备份库也需要记录扫描版本。与文件引用一起提交，中断后自动重试。
    @Synchronized fun scan(target: String, version: String): VideoScan? {
        if (scanned == null) {
            scanned = db.rawQuery("SELECT value FROM scan WHERE id=1",null).use {
                if (it.moveToFirst()) json.fromJson(it.getString(0),VideoScan::class.java) else null
            } ?: VideoScan("","",emptySet())
        }
        return scanned?.takeIf { it.target == target && it.version == version }
    }

    fun place(row: DownloadedVideoEntity): VideoPlace {
        val vps = app.videoIndex.link(row)
        if (vps?.released == true) return VideoPlace.CLOUD
        return app.videoIndexFor(BackupPolicy.selected(app)).localPlace(row, vps)
    }

    private fun localPlace(row: DownloadedVideoEntity, vps: VideoLink?): VideoPlace {
        val target = prefs.getString("destination",null) ?: return VideoPlace.LOCAL
        val head = prefs.getString("head",null) ?: return VideoPlace.LOCAL
        val current = if (backupTarget == BackupTarget.VPS) vps else link(row)
        if (current?.target == target && current.version == head) return VideoPlace.BACKED
        val state = scan(target,head)
        return if (state == null || row.videoKey in state.pending) VideoPlace.PENDING else VideoPlace.LOCAL
    }

    private fun write(link: VideoLink) {
        db.replaceOrThrow("links", null, ContentValues().apply {
            put("work",link.work); put("value",json.toJson(link))
        })
    }

    @Synchronized fun save(link: VideoLink) {
        write(link)
        revision.update { it + 1 }
    }

    // 标签版本不检查本机文件，只推进此前已确认的关联。不能给新增或待核对的作品授予已备份状态。
    @Synchronized fun advanceTags(target: String, parent: String, catalog: Catalog) {
        val state = scan(target,parent) ?: return
        val links = catalog.items.mapNotNull { item ->
            if (item.type != "video") return@mapNotNull null
            val link = get(item.id) ?: return@mapNotNull null
            if (link.target != target || link.version != parent || link.released ||
                link.video.ref != item.members.single().ref) return@mapNotNull null
            link.copy(version = catalog.versionId)
        }
        commit(state.copy(version = catalog.versionId),links)
    }

    // 日常发布与旧版本迁移共用提交逻辑。上传检查点不能证明作品已发布。
    fun published(target: String, catalog: Catalog, plan: Plan) {
        val links = catalog.items.mapNotNull { item ->
            if (item.type != "video" || item.cloudOnly) return@mapNotNull null
            val files = plan.sources[item.id] ?: return@mapNotNull null
            val source = files.singleOrNull { it.member.role == "video" } ?: return@mapNotNull null
            val member = item.members.single()
            if (source.member.ref.digest != member.ref.digest) return@mapNotNull null
            VideoLink(item.id,target,catalog.versionId,member,source.original,
                files.singleOrNull { it.member.role == "cover" }?.original.orEmpty(),false)
        }
        commit(VideoScan(target,catalog.versionId,emptySet()),links)
    }

    @Synchronized fun commit(state: VideoScan, links: List<VideoLink>) {
        db.beginTransaction()
        try {
            // 仅替换有本地原件的关联。保留所有目标的手动释放凭据，断开账号也能保护记录。
            val next = links.associateBy { it.work }.toMutableMap()
            val obsolete = mutableListOf<String>()
            db.rawQuery("SELECT value FROM links",null).use { rows ->
                while (rows.moveToNext()) {
                    val old = json.fromJson(rows.getString(0),VideoLink::class.java)
                    when {
                        old.released || next[old.work] == old -> next.remove(old.work)
                        old.work !in next -> obsolete += old.work
                    }
                }
            }
            for (work in obsolete) db.delete("links","work=?",arrayOf(work))
            next.values.forEach(::write)
            db.replaceOrThrow("scan",null,ContentValues().apply { put("id",1); put("value",json.toJson(state)) })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        scanned = state
        revision.update { it + 1 }
    }
}
