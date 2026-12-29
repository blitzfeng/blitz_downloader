package com.blitz.downloader.cloud

import com.blitz.core.nas.NasTransport
import com.blitz.core.nas.NasUse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// 选择的授权范围直接体现在持久化地址中，切换账号根时不可沿用旧库的断点。
internal enum class HomeBackupRoot(val path: String, val title: String, val hint: String) {
    DEDICATED("/dav/", "专用账号", "账号根已映射到 /BlitzDownloader"),
    FULL_DISK("/dav/BlitzDownloader/", "全盘普通账号", "使用硬盘上已有的 /BlitzDownloader 目录");

    fun address(site: String) = if (site.isBlank()) "" else site.removeSuffix("/") + path

    companion object {
        fun matches(site: String?, address: String?) =
            !site.isNullOrBlank() && entries.any { it.address(site) == address }

        fun check(path: String) = entries.find { it.path == path }
            ?: throw Problem("家庭备份只允许专用账号根或全盘账号的 /BlitzDownloader 目录")
    }
}

// 旧配置、工作名称、密钥别名和视频释放凭据全部保留给 VPS。
internal enum class BackupTarget(
    val title: String, val queue: String, val directory: String, val alias: String,
    val work: String, val notificationId: Int
) {
    VPS("VPS", "cloud_queue", "cloud", "blitz.cloud.v1", "cloud-publish", BackupNotification.ID),
    HOME("家庭 NAS", "home_cloud_queue", "home-cloud", "blitz.home.cloud.v1", "home-cloud-publish", 28742);

    fun destination(account: Account, library: String): String {
        val id = account.destination() + library
        return hash(if (this == HOME) "home\n$id" else id)
    }

    fun discover(dav: WebDav): List<String> = when (this) {
        VPS -> dav.probe()
        HOME -> dav.libraries()
    }

    companion object {
        const val EXTRA = "backupTarget"
        // 只有缺失字段的旧任务可使用默认值，无法识别的目标禁止回退。
        fun fromWork(name: String?): BackupTarget? = if (name == null) VPS else entries.find { it.name == name }
    }
}

internal suspend fun <T> CloudStore.withDav(
    account: Account,
    wifiOnly: Boolean,
    guard: () -> Unit = {},
    block: suspend (WebDav) -> T
): T {
    val context = currentCoroutineContext()
    fun checkActive() {
        context.ensureActive()
        guard()
    }
    checkActive()
    if (target == BackupTarget.VPS) return block(app.cloudClient(account, ::checkActive))
    val root = account.root()
    HomeBackupRoot.check(root.encodedPath)
    return NasTransport.get(app).withLease(root, NasUse.WEBDAV, wifiOnly) { lease ->
        val dav = WebDav(account, lease.client.newBuilder(), guard = {
            checkActive()
            lease.guard()
        }, registerPool = lease::register, home = true)
        // 任务恢复时也要检查账号授权根，防止服务端改为全盘映射。
        dav.checkHomeRoot()
        block(dav)
    }
}
