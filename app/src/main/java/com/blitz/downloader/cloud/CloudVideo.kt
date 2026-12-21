package com.blitz.downloader.cloud

import android.media.MediaDataSource
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.blitz.downloader.BlitzApp
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import okhttp3.Call
import okio.ByteString.Companion.toByteString

private const val BLOCK = 512 * 1024

internal fun onWifi(app: BlitzApp): Boolean {
    val manager = app.getSystemService(ConnectivityManager::class.java) ?: return false
    return manager.getNetworkCapabilities(manager.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
}

internal object VideoCache {
    val limits = listOf(256,512,1024,2048)
    private fun prefs(app: BlitzApp) = app.getSharedPreferences("video_cache",0)
    fun limit(app: BlitzApp) = prefs(app).getInt("limit",512)
    private fun dir(app: BlitzApp) = File(app.cacheDir,"video-blocks")
    @Synchronized fun size(app: BlitzApp) = dir(app).listFiles()?.sumOf { it.length() } ?: 0L

    @Synchronized fun resize(app: BlitzApp, mib: Int) {
        require(mib in limits)
        prefs(app).edit().putInt("limit",mib).apply()
        trim(app,mib * 1048576L)
    }

    @Synchronized fun clear(app: BlitzApp) = trim(app,0)

    private fun trim(app: BlitzApp, max: Long) {
        val files = dir(app).listFiles() ?: return
        var bytes = files.sumOf { it.length() }
        if (bytes <= max) return
        for (file in files.sortedBy { it.lastModified() }) {
            val length = file.length()
            if (file.delete()) bytes -= length
            if (bytes <= max) break
        }
        ensure(bytes <= max,"部分缓存无法清理")
    }

    @Synchronized fun get(app: BlitzApp, key: String, count: Int): ByteArray? {
        val file = File(dir(app),key)
        if (!file.isFile) return null
        return try {
            ensure(file.length() == count + 32L,"缓存长度异常")
            val data = file.readBytes()
            val bytes = data.copyOfRange(32,data.size)
            ensure(data.copyOfRange(0,32).contentEquals(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "缓存已损坏")
            file.setLastModified(System.currentTimeMillis())
            bytes
        } catch (_: IOException) { file.delete(); null }
    }

    @Synchronized fun put(app: BlitzApp, key: String, bytes: ByteArray) {
        val root = dir(app)
        root.mkdirs()
        val temp = File.createTempFile("new-", ".tmp",root)
        try {
            temp.outputStream().use {
                it.write(MessageDigest.getInstance("SHA-256").digest(bytes))
                it.write(bytes)
            }
            trim(app,limit(app) * 1048576L)
            temp.renameTo(File(root,key))
        } finally { temp.delete() }
    }
}

// 只接受本机已释放的作品编号，不接受外部提供的 URL 或网盘路径。
internal class CloudVideo private constructor(
    private val app: BlitzApp, private val link: VideoLink, private val config: Config,
    private val lease: Closeable, private val allowMobile: Boolean
) : MediaDataSource() {
    private val prefs = CloudStore(app).prefs
    private val remote = link.remote(config)
    private val dav = app.cloudClient(config.account,::guard)
    @Volatile private var closed = false
    @Volatile private var request: Call? = null
    private var offset = -1L
    private var block = ByteArray(0)

    private fun guard() {
        ensure(!closed && prefs.getString("generation",null) == config.generation,"已关闭或网盘设置已变化")
    }

    override fun getSize() = link.video.size

    @Synchronized override fun readAt(position: Long, buffer: ByteArray, target: Int, size: Int): Int {
        guard()
        if (size == 0) return 0
        if (position < 0 || position >= getSize()) return -1
        val start = position / BLOCK * BLOCK
        if (start != offset) {
            val count = minOf(BLOCK.toLong(),getSize()-start).toInt()
            val key = hash("${link.target}:${link.video.sha256}:$start")
            block = VideoCache.get(app,key,count) ?: run {
                ensure(allowMobile || onWifi(app),"网络已切换，请确认流量使用")
                val data = dav.range(remote,start,count,getSize()) { call ->
                    request = call
                    if (closed) call?.cancel()
                }
                if (count.toLong() == getSize()) ensure(data.inputStream().transfer() == link.video.ref.digest,"视频内容已变化")
                try { VideoCache.put(app,key,data) } catch (_: IOException) { /* 空间不足时继续在线播放 */ }
                data
            }
            offset = start
        }
        val from = (position-start).toInt()
        val n = minOf(size,block.size-from)
        block.copyInto(buffer,target,from,from+n)
        return n
    }

    fun stream(): InputStream = object : InputStream() {
        private var position = 0L
        private val digest = MessageDigest.getInstance("SHA-256")
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one) == -1) -1 else one[0].toInt() and 255
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = readAt(position,b,off,len)
            if (n > 0) {
                digest.update(b,off,n)
                position += n
                if (position == getSize()) ensure(digest.digest().toByteString().hex() == link.video.sha256,
                    "导出内容校验失败，请清理缓存后重试")
            }
            return n
        }
        override fun close() = this@CloudVideo.close()
    }

    override fun close() {
        closed = true
        request?.cancel()
        lease.close()
    }

    companion object {
        fun open(app: BlitzApp, work: String, allowMobile: Boolean, expected: VideoLink? = null): CloudVideo {
            val link = app.videoIndex.get(work)?.takeIf { it.released && (expected == null || expected == it) }
                ?: throw Problem("作品状态已变化，请刷新列表")
            val config = CloudStore(app).config() ?: throw Problem("请先连接原网盘")
            val lease = VideoUse.acquire(link.path)
            try {
                ensure(app.videoIndex.get(work) == link,"作品状态已变化")
                return CloudVideo(app,link,config,lease,allowMobile)
            } catch (e: Exception) { lease.close(); throw e }
        }
    }
}
