package com.blitzfeng.blitzwatch.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.blitzfeng.blitzwatch.data.library.Film
import com.blitzfeng.blitzwatch.data.library.HomeRevision
import com.blitzfeng.blitzwatch.data.library.PlaybackPoint
import com.blitzfeng.blitzwatch.data.library.sameVersion
import java.io.File

internal enum class Route(val label: String? = null) {
    NONE, OTHER, MOBILE("移动网络"), LTE(" 4G 网络"), NR(" 5G 网络"),
}

internal fun Context.route(): Route {
    val manager = getSystemService(ConnectivityManager::class.java)
    val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return Route.NONE
    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return Route.NONE
    // 无需电话权限，不用带宽猜测制式，也不推断 Wi-Fi 热点的上游。
    return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) Route.MOBILE else Route.OTHER
}

internal class MobileNotice {
    private var sent = false
    @Synchronized fun update(route: Route, reading: Boolean, car: Boolean): String? {
        if (route.label == null) sent = false
        if (!reading || sent || route.label == null || !car) return null
        sent = true
        return "正在使用${route.label}，继续播放"
    }
}

internal fun allowNext(running: Boolean, stable: Boolean, bufferedMs: Long, ready: Boolean) =
    stable && (ready || bufferedMs >= 8000 || running && bufferedMs > 3000)

internal data class DownloadPressure(val blocked: Boolean = false, val prefetch: Boolean = false)

// 播放器持有文件直到解码器释放，预取探测不持有读者。
internal data class LocalCopy(val film: Film, val file: File,
    val retain: () -> Boolean = { true }, val release: () -> Unit = {}) {
    fun readable() = file.isFile && file.canRead() && file.length() == film.asset.size
}

internal interface LocalCopies {
    suspend fun find(revision: HomeRevision, id: String): LocalCopy? = null
    suspend fun ids(revision: HomeRevision): List<String> = emptyList()
}

internal object NoCopies : LocalCopies

// 整片允许选择旧版。片中重取或续播时必须匹配实际版本，跳过其他作品时不继承前一条的断点。
internal fun LocalCopy.matches(
    revision: HomeRevision, id: String, required: Film?, point: PlaybackPoint?,
): Boolean {
    val asset = film.asset
    return asset.localId == revision.localId && asset.videoId == id && asset.role == "video" &&
        (required == null || asset.sameVersion(required.asset)) &&
        (point == null || point.videoId != id || point.matches(asset)) && readable()
}
