package com.blitz.downloader.cloud

import com.blitz.downloader.BlitzApp
import androidx.room.withTransaction
import com.blitz.downloader.model.RecoveryInputs
import com.blitz.downloader.model.RecoveryNames
import com.blitz.downloader.model.hasUnknownHistory
import com.blitz.downloader.util.MediaOrientationProbe
import java.io.Closeable
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

// 普通读者可共享。释放或回存时拒绝新读者，避免播放器或导出读到半份文件。
internal object VideoUse {
    private val active = mutableMapOf<String,Int>()
    @Synchronized fun acquire(path: String, write: Boolean = false): Closeable {
        val key = RecoveryNames.logical(path).lowercase()
        val count = active[key] ?: 0
        ensure(count == 0 || (!write && count > 0),"视频正在播放、导出或处理中")
        active[key] = if (write) -1 else count + 1
        val closed = AtomicBoolean()
        return Closeable {
            if (closed.compareAndSet(false,true)) synchronized(this) {
                val readers = active.getValue(key)
                if (readers <= 1) active.remove(key) else active[key] = readers - 1
            }
        }
    }
}

internal data class VideoChoice(val row: Long, val link: VideoLink, val cover: Member?, val repair: Boolean)
internal data class VideoBatch(val ready: List<VideoChoice>, val skipped: List<String>) {
    val bytes get() = ready.sumOf { it.link.video.size }
}

internal class VideoStorage(private val app: BlitzApp) {
    private val store = CloudStore(app)
    private val dao = app.database.downloadedVideoDao()
    private val access = app.mediaRecovery.access
    private val index = app.videoIndex

    // 只有确认按钮传入已预览的清单。预览和执行均重新检查每一项。
    suspend fun run(ids: List<Long>, restore: Boolean, confirmed: List<VideoChoice>? = null,
                    progress: (Int,Int) -> Unit = { _,_ -> }): VideoBatch = withContext(Dispatchers.IO) {
        CloudStore.transfer.withLock {
            val context = currentCoroutineContext()
            val config = store.config() ?: throw Problem("请先连接原网盘和备份库")
            fun guard() {
                context.ensureActive()
                ensure(store.prefs.getString("generation",null) == config.generation,"网盘设置已变化，请重新选择")
            }
            val dav = app.cloudClient(config.account,::guard)
            val publication = Publication(dav,config.library)
            fun latest(): Catalog {
                val history = publication.history(latestOnly = true)
                history.writable()
                val c = history.latest?.catalog ?: throw Problem("没有已发布的完整备份")
                ensure(store.prefs.getString("head",null) == c.versionId,"远端版本已更新，请先核对备份")
                return c
            }
            val catalog = latest()
            val items = catalog.items.associateBy { it.id }
            val ready = mutableListOf<VideoChoice>()
            val skipped = mutableListOf<String>()
            val selected = ids.distinct()
            val accepted = confirmed?.associateBy { it.row }
            val paths = dao.getAll().flatMap { listOf(it.videoPath,RecoveryNames.logical(it.coverPath)) }
                .groupingBy { it.lowercase() }.eachCount()
            val inputs = app.database.mediaRecoveryDao().provenanceInputs().map {
                json.fromJson(it,RecoveryInputs::class.java)
            }
            val references = inputs.flatMap { it.members + it.evidence + listOfNotNull(it.cover) }
                .groupingBy { it.lowercase() }.eachCount()
            for ((i,id) in selected.withIndex()) {
                guard()
                progress(i+1,selected.size)
                var label = "记录 $id"
                try {
                    val row = dao.getByRowId(id) ?: throw Problem("记录已变化")
                    val path = row.videoPath
                    label = path.substringAfterLast('/').ifBlank { label }
                    ensure(row.mediaType == "video" && !row.hasLivePhoto && validSource(path) &&
                        path.substringBeforeLast('/') == RecoveryNames.root + "/videos" && path.endsWith(".mp4",true),
                        "仅支持普通 MP4 视频")
                    ensure(access.canUseFile(),"需要本地文件读写权限")
                    val record = if (row.hasUnknownHistory) app.database.mediaRecoveryDao().provenance(row.awemeId) else null
                    if (row.hasUnknownHistory && row.awemeId.isNotBlank()) ensure(record != null,"缺少已确认恢复清单")
                    val restored = record?.let {
                        ensure(it.videoRowId == row.id,"恢复记录已变化")
                        json.fromJson(it.inputsJson,RecoveryInputs::class.java).also { input ->
                            ensure(input.main == path && input.members == listOf(path),"恢复清单与原件不一致")
                        }
                    }
                    ensure(paths[path.lowercase()] == 1 && (references[path.lowercase()] ?: 0) ==
                        (if (restored == null) 0 else 1),"原件路径被其他记录引用")
                    val item = items[row.videoKey] ?: throw Problem("未在最新备份中找到作品")
                    ensure(item.type == "video" && item.members.size == 1,"不是独立视频")
                    val video = item.members.single()
                    val cover = RecoveryNames.logical(restored?.cover ?: row.coverPath)
                    val link = VideoLink(row.videoKey,config.destination,catalog.versionId,video,path,cover,true)
                    val previous = index.link(row)?.takeIf { it.released }
                    if (restore) {
                        ensure(previous != null && previous.target == link.target &&
                            previous.video.ref.digest == video.ref.digest,"没有对应的仅云端原件")
                    } else {
                        ensure(previous == null && !item.cloudOnly,"已释放或未完成本机备份")
                        ensure(validSource(cover) && cover.substringBeforeLast('/') == RecoveryNames.root + "/covers" &&
                            cover == RecoveryNames.logical(row.coverPath),"缺少独立本地封面路径")
                    }
                    val file = access.local(path)
                    ensure(file.parentFile?.canWrite() == true,"原目录不可写")
                    VideoUse.acquire(path,write = true).use {
                        val remote = link.remote(config)
                        val repair = !restore && access.definitelyMissing(cover)
                        val choice = VideoChoice(id,link,item.cover,repair)
                        if (accepted != null) ensure(accepted[id] == choice,"预览后文件或版本已变化")
                        if (restore) {
                            if (!access.definitelyMissing(path)) {
                                ensure(fileIdentity(access,path,false) != null && file.digest() == video.ref.digest,
                                    "原路径被占用，未覆盖")
                            } else {
                                ensure(file.parentFile!!.usableSpace > video.size,"本机空间不足")
                                ensure(dav.size(remote) == video.size,"云端原件不存在或大小不符")
                            }
                            if (accepted != null) {
                                if (access.definitelyMissing(path)) {
                                    install(dav,remote,video,file) { guard() }
                                }
                                ensure(file.digest() == video.ref.digest,"回存校验失败")
                                fileIdentity(access,path,false)?.let { index.remember(hash(link.target + "\n" + path),it,video.ref.digest) }
                                index.save(link.copy(released = false))
                            }
                        } else {
                            val stamp = fileIdentity(access,path,false) ?: throw Problem("原件不可读或路径不安全")
                            ensure(file.length() == video.size,"本地大小与备份不同")
                            if (repair) {
                                val member = item.cover ?: throw Problem("缺少可补齐的封面")
                                val coverFile = access.local(cover)
                                ensure(coverFile.parentFile?.canWrite() == true,"封面目录不可写")
                                if (accepted != null) install(dav,publication.base + member.path,member,coverFile) { guard() }
                                else dav.read(publication.base + member.path,member.ref.digest)
                            }
                            if (!repair || accepted != null) ensure(access.readableCover(cover),"封面不可读")
                            val checks = dav.hashes(listOf(remote))
                            if (checks == null) dav.read(remote,video.ref.digest)
                            else ensure(checks.single() == video.ref.digest,"云端视频校验失败")
                            ensure(file.inputStream().use { it.transfer { guard() } } == video.ref.digest,
                                "本地内容已变化，请重新备份")
                            if (accepted != null) {
                                ensure(latest().versionId == link.version,"备份版本已变化")
                                val dimensions = if (row.mediaWidth <= 0 || row.mediaHeight <= 0)
                                    MediaOrientationProbe.probe(file) else null
                                app.database.withTransaction {
                                    ensure(dao.getByRowId(id) == row,"作品已变化，请重新选择")
                                    ensure(dao.getAll().none { other -> other.id != id &&
                                        (other.videoPath.equals(path,true) || RecoveryNames.logical(other.coverPath).equals(path,true)) },
                                        "原件路径已被其他作品使用")
                                    if (row.hasUnknownHistory) ensure(app.database.mediaRecoveryDao().provenance(row.awemeId) == record,
                                        "恢复清单已变化")
                                    dimensions?.let { dao.updateMediaSize(row.awemeId,it.width,it.height) }
                                    synchronized(CloudStore.lock) {
                                        guard()
                                        ensure(access.readableCover(cover) && fileIdentity(access,path,false) == stamp,
                                            "原件或封面已变化")
                                        // 先记录回存凭据，意外中断后只允许手动回存，绝不自动补删。
                                        index.save(link)
                                        try {
                                            ensure(fileIdentity(access,path,false) == stamp,"原件已变化")
                                            access.deleteRecordedMediaFile(path)
                                        } catch (e: Exception) {
                                            if (file.isFile) index.save(link.copy(released = false))
                                            throw e
                                        }
                                    }
                                }
                            }
                        }
                        ready += choice
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    skipped += label + " · " + ((e as? Problem)?.reason ?: "核对失败，请检查网络、文件和权限")
                }
            }
            VideoBatch(ready,skipped)
        }
    }

    private fun install(dav: WebDav, remote: String, member: Member, file: File, guard: () -> Unit) {
        val temp = File.createTempFile(".blitz-", ".part",file.parentFile)
        try {
            temp.outputStream().use { out ->
                dav.read(remote,member.ref.digest,out,member.size)
                out.fd.sync()
            }
            ensure(temp.digest() == member.ref.digest,"回存暂存文件校验失败")
            guard()
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                java.nio.file.Files.move(temp.toPath(),file.toPath())
            } else {
                ensure(file.createNewFile(),"原路径被占用，未覆盖")
                if (!temp.renameTo(file)) {
                    if (file.length() == 0L) file.delete()
                    throw Problem("文件写入失败")
                }
            }
        } finally { temp.delete() }
    }
}
