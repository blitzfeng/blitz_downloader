package com.blitz.downloader.cloud

import com.blitz.core.cloud.safeId
import com.blitzfeng.core.pairing.Candidate
import com.blitzfeng.core.pairing.siteRoot
import com.blitzfeng.core.pairing.PairingCoordinator
import kotlinx.coroutines.*

internal class PairingSource(val site: String?, val library: String, private val generation: String) {
    fun prepare(latest: Config?, address: String, user: String, password: String): Candidate {
        val current = project(latest)
        if (latest == null || current == null || current.generation != generation ||
            current.library != library || current.site != site) throw Problem("备份配置已变化，请重新扫码")
        if (latest.account.user.trim().equals(user.trim(), true) || latest.account.password == password)
            throw Problem("请使用与备份账号、密码均不同的独立只读身份")
        if (siteRoot(address) == null || site != null && site != address) throw Problem("请核对 HTTPS 站点和代理路径")
        return Candidate(address, library, user.trim(), password)
    }

    companion object {
        fun project(config: Config?): PairingSource? {
            if (config == null || !safeId.matches(config.library)) return null
            val raw = config.account.address.removeSuffix("/")
            val root = if (raw.endsWith("/dav") && siteRoot(raw) != null)
                siteRoot(raw.removeSuffix("dav")) else null
            return PairingSource(root, config.library, config.generation)
        }
    }
}

internal sealed interface SourceRead {
    class Available(val source: PairingSource) : SourceRead
    object Missing : SourceRead
    object Failed : SourceRead
}

/** 主线程串行启动或撤销读取。旧任务即使在等待存储锁时被取消，也不能再触发权限或相机。 */
internal class ScanLoader(private val read: () -> Config?) {
    constructor(app: com.blitz.downloader.BlitzApp) : this({ CloudStore(app).config() })

    private var pending: Job? = null

    fun start(scope: CoroutineScope, complete: (SourceRead) -> Unit) {
        if (pending != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = withContext(Dispatchers.IO) {
                try {
                    PairingSource.project(read())?.let(SourceRead::Available) ?: SourceRead.Missing
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    SourceRead.Failed
                }
            }
            if (isActive && pending === coroutineContext.job) {
                pending = null
                complete(result)
            }
        }
        pending = job
        job.start()
    }

    fun cancel() {
        pending?.cancel()
        pending = null
    }

    suspend fun submit(link: PairingCoordinator, original: PairingSource, site: String,
        user: String, password: String) = withContext(Dispatchers.IO) {
        synchronized(CloudStore.lock) {
            ensureActive()
            val latest = try {
                read()
            } catch (_: Exception) {
                throw Problem(READ_FAILED)
            }
            ensureActive()
            link.submit(original.prepare(latest, site, user, password))
        }
    }

    companion object {
        const val READ_FAILED = "无法读取或解密本机备份配置，请检查设备解锁和存储状态后重试"
    }
}
