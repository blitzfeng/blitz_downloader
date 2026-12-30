package com.blitz.core.nas

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.net.InetSocketAddress

internal data class NetworkState(
    val id: Long, val wifi: Boolean, val vpn: Boolean,
    val mobileId: Long = 0, val wifiId: Long = 0,
    val gateway: java.net.InetAddress? = null,
)

internal interface Networks {
    fun current(): NetworkState
    fun observe(change: () -> Unit)
}

internal class HomePath(
    val route: NasRoute, val target: InetSocketAddress, val description: String,
    val check: () -> Unit = {}, val close: () -> Unit = {},
)

internal fun interface Connector {
    suspend fun connect(config: HomeConfig, network: NetworkState, wifiOnly: Boolean,
                        report: (String) -> Unit): HomePath
}

/**
 * 每进程仅一个组网实例。gate 串行化建连与配置写入，短临界区只管理引用和代次。
 * 调用方借用独立的取消域，不能把客户端保存到租约生命周期之外。
 */
class NasTransport internal constructor(
    private val vault: ConfigStore,
    private val networks: Networks,
    internal val node: NasNode,
    private val connector: Connector,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val idleMs: Long = 300_000,
    private val builder: () -> OkHttpClient.Builder = { OkHttpClient.Builder() },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    companion object {
        @Volatile private var singleton: NasTransport? = null
        fun get(context: Context): NasTransport = singleton ?: synchronized(this) {
            singleton ?: run {
                val app = context.applicationContext
                val node = when (app.packageName) {
                    "com.blitzfeng.blitzwatch" -> NasNode.WATCH
                    "com.blitz.downloader.nasprobe" -> NasNode.PROBE
                    else -> NasNode.DOWNLOADER
                }
                NasTransport(NasVault(app), AndroidNetworks(app), node, AndroidConnector(node))
                    .also { singleton = it }
            }
        }
    }

    private class Generation(val network: NetworkState, val site: HttpUrl, val binding: String?) {
        val pool = ConnectionPool()
        val leases = mutableSetOf<NasLease>()
        var path: HomePath? = null
        var base: OkHttpClient? = null
        var idle: Job? = null
        var monitor: Job? = null
        var connecting: Job? = null
        @Volatile var invalid: NasError? = null
    }

    private val lock = Any()
    private val gate = Mutex()
    private val configGate = Mutex()
    private var disconnectVersion = 0L
    private val state = MutableStateFlow("家庭连接未启动")
    val status = state.asStateFlow()
    private var current: Generation? = null
    private var cleanup: Job? = null

    init {
        networks.observe {
            val network = networks.current()
            synchronized(lock) {
                current?.takeIf { it.network != network }?.let { invalidate(it, NasError.NETWORK_CHANGED) }
            }
        }
    }

    fun isWifi(): Boolean = networks.current().wifi
    fun disconnect() = synchronized(lock) {
        disconnectVersion++
        current?.let { invalidate(it, NasError.CLOSED) }
        state.value = "家庭连接已断开"
    }

    // 在锁内摘除旧代，原生销毁可阻塞，在下一次启动前等待其完成。
    private fun invalidate(gen: Generation, reason: NasError) = synchronized(lock) {
        if (current !== gen) return@synchronized
        current = null
        gen.invalid = reason
        gen.idle?.cancel()
        gen.monitor?.cancel()
        gen.connecting?.cancel()
        state.value = reason.hint
        val leases = gen.leases.toList()
        val previousCleanup = cleanup
        cleanup = scope.launch {
            previousCleanup?.join()
            leases.forEach { it.stop(reason) }
            gen.pool.evictAll()
            gen.monitor?.join()
            gen.path?.close?.invoke()
        }
    }

    private fun load(): HomeConfig? = try {
        vault.load().also {
            if (it == null) synchronized(lock) {
                current?.takeIf { it.binding == null }?.let { gen -> invalidate(gen, NasError.UNCONFIGURED) }
            }
        }
    } catch (_: Exception) {
        synchronized(lock) {
            current?.let { invalidate(it, NasError.STORAGE) }
            state.value = NasError.STORAGE.hint
        }
        throw NasFailure(NasError.STORAGE)
    }

    internal suspend fun settings() = withContext(io) { configGate.withLock { load() } }
    suspend fun savedSite(): String? = settings()?.site?.toString()

    internal suspend fun replace(config: HomeConfig?) {
        withContext(io) {
            configGate.withLock {
                disconnect()
                try {
                    if (config == null) vault.clear() else vault.save(config)
                    state.value = if (config == null) "家庭站点未配置" else "家庭连接未启动"
                } catch (_: Exception) {
                    state.value = NasError.STORAGE.hint
                    throw NasFailure(NasError.STORAGE)
                }
            }
        }
    }

    suspend fun acquire(root: HttpUrl, use: NasUse, wifiOnly: Boolean = false): NasLease =
        acquireInternal(root, use, wifiOnly, null)

    private suspend fun acquireInternal(
        root: HttpUrl, use: NasUse, wifiOnly: Boolean, personal: PersonalAccess?,
    ): NasLease {
        // 用户主动断开时，已排队的请求同样失效，避免前一个刚停止、后一个又启动。
        val version = synchronized(lock) { disconnectVersion }
        var borrowed: NasLease? = null
        try {
            return withContext(io) {
                gate.withLock {
                    val config = personal?.config ?: configGate.withLock { load() } ?: throw NasFailure(NasError.UNCONFIGURED)
                    val matches = when (use) {
                        NasUse.WEBDAV -> root == config.site.resolve("/dav/") ||
                            root == config.site.resolve(FULL_DISK_BACKUP)
                        NasUse.OPENLIST -> root == config.site
                    }
                    if (!matches) throw NasFailure(NasError.TARGET)
                    val network = networks.current()
                    if (wifiOnly && !network.wifi) throw NasFailure(NasError.WIFI_REQUIRED)
                    if (network.id == 0L) throw NasFailure(NasError.OFFLINE)
                    val gen = synchronized(lock) {
                        personal?.checkActive()
                        if (version != disconnectVersion) throw NasFailure(NasError.CLOSED)
                        current?.takeIf { it.network != network }?.let { invalidate(it, NasError.NETWORK_CHANGED) }
                        current?.takeIf { it.site != config.site || it.binding != personal?.binding }?.let { invalidate(it, NasError.CLOSED) }
                        current ?: Generation(network, config.site, personal?.binding).also { current = it }
                    }
                    try {
                        if (gen.path == null) start(gen, config, wifiOnly)
                        currentCoroutineContext().ensureActive()
                        synchronized(lock) {
                            gen.invalid?.let { throw NasFailure(it) }
                            val path = checkNotNull(gen.path)
                            gen.idle?.cancel()
                            NasLease(path.route, root, use, checkNotNull(gen.base),
                                { gen.invalid?.let { throw NasFailure(it) }; personal?.checkActive() },
                                { release(gen, it) }, personal?.interceptor(checkNotNull(gen.base)),
                                watch = node == NasNode.WATCH).also {
                                gen.leases += it
                                borrowed = it
                            }
                        }
                    } catch (e: Exception) {
                        synchronized(lock) {
                            if (gen.leases.isEmpty()) invalidate(gen, (e as? NasFailure)?.reason ?: NasError.CLOSED)
                        }
                        throw e
                    }
                }
            }
        } catch (e: Exception) {
            borrowed?.close()
            throw e
        }
    }

    private suspend fun start(gen: Generation, config: HomeConfig, wifiOnly: Boolean) = supervisorScope {
        val opening = async(start = CoroutineStart.LAZY) {
            synchronized(lock) { cleanup }?.join()
            ensureActive()
            val path = connector.connect(config, gen.network, wifiOnly) { message ->
                synchronized(lock) { if (current === gen) state.value = message }
            }
            val base = try {
                builder().mappedTo(config.site, path.target).connectionPool(gen.pool).build()
            } catch (error: Exception) {
                path.close()
                throw error
            }
            val accepted = synchronized(lock) {
                if (current !== gen) false else {
                    gen.path = path
                    gen.base = base
                    state.value = path.description
                    gen.connecting = null
                    gen.monitor = scope.launch {
                        while (isActive) {
                            delay(2_000)
                            try {
                                if (networks.current() != gen.network) throw NasFailure(NasError.NETWORK_CHANGED)
                                path.check()
                            } catch (failure: NasFailure) {
                                invalidate(gen, failure.reason)
                                break
                            }
                        }
                    }
                    true
                }
            }
            if (!accepted) path.close()
        }
        synchronized(lock) {
            gen.invalid?.let { throw NasFailure(it) }
            gen.connecting = opening
        }
        try {
            opening.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw NasFailure(gen.invalid ?: NasError.CLOSED)
        }
    }

    private fun release(gen: Generation, lease: NasLease) = synchronized(lock) {
        gen.leases.remove(lease)
        if (gen.leases.isEmpty() && current === gen) {
            gen.idle = scope.launch {
                delay(idleMs)
                synchronized(lock) {
                    if (current === gen && gen.leases.isEmpty()) {
                        invalidate(gen, NasError.CLOSED)
                        state.value = "家庭连接已空闲断开"
                    }
                }
            }
        }
    }

    suspend fun <T> withLease(
        root: HttpUrl, use: NasUse, wifiOnly: Boolean = false, block: suspend (NasLease) -> T,
    ): T = borrow(root, use, wifiOnly, null, block)

    internal suspend fun <T> borrow(
        root: HttpUrl, use: NasUse, wifiOnly: Boolean, access: PersonalAccess?, block: suspend (NasLease) -> T,
    ): T = coroutineScope {
        acquireInternal(root, use, wifiOnly, access).use { lease ->
            // 普通 Job.invokeOnCompletion 会等阻塞的 execute() 返回，需在父协程取消时立即关掉调用。
            val cancellation = launch(io, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { lease.close() }
            }
            try {
                withContext(io) { block(lease) }
            } catch (error: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                lease.guard()
                throw error
            } finally {
                cancellation.cancel()
            }
        }
    }
}
