package com.blitz.downloader.cloud

import android.os.BatteryManager
import com.blitz.core.nas.NasTransport
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.model.RecoveryNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class HistoryProgress(val message: String = "", val running: Boolean = false)

/** 补齐早期备份缺少的本机关联。只读已提交清单，绝不发起备份或修改业务库。 */
internal class VideoHistory(private val app: BlitzApp, private val index: VideoIndex) {
    private val checking = Mutex()
    val progress = MutableStateFlow(HistoryProgress())

    suspend fun check(force: Boolean = false) {
        if (!checking.tryLock()) return
        try {
            val store = CloudStore(app, index.backupTarget)
            val prefs = store.prefs
            val version = prefs.getString("head",null)
            val target = prefs.getString("destination",null)
            if (target == null || version == null) {
                progress.value = HistoryProgress(if (force) "请先连接已有备份的网盘和备份库" else "")
                return
            }
            if (!force && index.scan(target,version)?.pending?.isEmpty() == true) return
            val config = store.config() ?: throw Problem("请先重新连接网盘")
            val destination = store.target.destination(config.account, config.library)
            val context = currentCoroutineContext()
            fun guard() {
                context.ensureActive()
                ensure(destination == target && prefs.getString("generation",null) == config.generation &&
                    prefs.getString("head",null) == version,"备份配置或版本已变化，请重试")
            }
            fun networkGuard() {
                guard()
                ensure(!config.wifi || (if (store.target == BackupTarget.HOME) NasTransport.get(app).isWifi()
                    else onWifi(app)),"请连接 Wi-Fi 后重试")
                ensure(!config.charging || app.getSystemService(BatteryManager::class.java).isCharging,
                    "请连接充电器后重试")
            }
            networkGuard()
            progress.value = HistoryProgress("正在读取备份清单…",true)
            val catalog = store.withDav(config.account, config.wifi, ::networkGuard) { dav ->
                val history = Publication(dav,config.library).history(latestOnly = true)
                history.writable()
                dav.guard()
                history.latest?.catalog ?: throw Problem("未找到完整备份，请检查网盘连接")
            }
            ensure(catalog.versionId == version,"网盘版本已变化，请先在备份页核对")
            val videos = catalog.items.filter { it.type == "video" }.associateBy { it.id }
            val rows = app.database.downloadedVideoDao().getAllByMediaType("video")
            val access = app.mediaRecovery.access
            val scanner = CloudSnapshot(app,target = target,incremental = true,backupTarget = store.target)
            val links = mutableListOf<VideoLink>()
            val pending = mutableSetOf<String>()
            for ((i,row) in rows.withIndex()) {
                guard()
                if (i % 10 == 0) progress.value = HistoryProgress("核对本机视频 ${i+1} / ${rows.size}",true)
                val item = videos[row.videoKey] ?: continue
                val path = row.videoPath
                if (!validSource(path) || app.videoIndex.link(row)?.released == true) continue
                val member = item.members.single()
                try {
                    if (access.metadata(path).first != member.size) continue
                    val local = scanner.source(path,1,"video") { context.ensureActive() }
                    if (local.member.ref.digest != member.ref.digest) continue
                    links += VideoLink(item.id,target,version,member,path,RecoveryNames.logical(row.coverPath),false)
                } catch (e: CancellationException) { throw e }
                catch (_: java.io.IOException) { pending += item.id }
                catch (_: SecurityException) { pending += item.id }
                catch (_: IllegalArgumentException) { pending += item.id }
            }
            // 读大文件时不占用传输锁。落库时只接受本次核对的账号、库和版本。
            CloudStore.transfer.withLock {
                synchronized(CloudStore.lock) {
                    guard()
                    index.commit(VideoScan(target,version,pending),links)
                }
            }
            val skipped = if (pending.isEmpty()) "" else "，${pending.size} 条待核对，请检查文件和权限后重试"
            progress.value = HistoryProgress("已关联 ${links.size} 条本地视频$skipped")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            progress.value = HistoryProgress("历史备份核对未完成，" + e.display())
        } finally {
            checking.unlock()
        }
    }
}
