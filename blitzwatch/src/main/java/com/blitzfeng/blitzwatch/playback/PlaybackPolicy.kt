package com.blitzfeng.blitzwatch.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.blitzfeng.blitzwatch.data.library.Film
import com.blitzfeng.blitzwatch.data.library.HomeRevision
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

// P6 提供已校验副本，必须按授权库、作品和原件版本查询。移除后仍可由副本提供原资料。
internal data class LocalCopy(val film: Film, val file: File) {
    fun readable() = file.isFile && file.canRead() && file.length() == film.asset.size
}

internal interface LocalCopies {
    suspend fun find(revision: HomeRevision, id: String): LocalCopy? = null
    suspend fun ids(revision: HomeRevision): List<String> = emptyList()
}

internal object NoCopies : LocalCopies
