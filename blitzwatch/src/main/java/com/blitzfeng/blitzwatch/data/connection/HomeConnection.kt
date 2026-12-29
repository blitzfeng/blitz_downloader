package com.blitzfeng.blitzwatch.data.connection

import com.blitz.core.nas.*
import com.blitz.core.cloud.PublicCommit
import com.blitz.core.cloud.safeId
import com.blitzfeng.blitzwatch.data.VideoCatalog
import com.blitzfeng.blitzwatch.data.library.*
import com.google.gson.JsonObject
import kotlinx.coroutines.*
import okhttp3.Request
import java.util.concurrent.TimeUnit

internal suspend fun OpenListApi.homeSources(session: Session): Set<HomeSource> {
    val names = hashSetOf<String>()
    val sources = mutableSetOf<HomeSource>()
    var total: Long? = null
    var page = 1
    do {
        val data = list(session, "/.blitz/indexes", page++)
        val count = data.integer("total") ?: fail(Problem.PAGING)
        if (count !in 0..10_000L || total != null && total != count) fail(Problem.PAGING)
        total = count
        val rows = data.get("content")
        if (count == 0L && rows?.isJsonNull == true) break
        if (rows == null || !rows.isJsonArray || rows.asJsonArray.size() > 200 ||
            rows.asJsonArray.size() == 0 && count > 0) fail(Problem.PAGING)
        for (element in rows.asJsonArray) {
            val row = element as? JsonObject ?: fail(Problem.PAGING)
            val name = row.string("name")
            if (!names.add(name) || names.size > count) fail(Problem.PAGING)
            if (row.boolean("is_dir") == true) HomeSource.entries.find { it.directory == name }?.let(sources::add)
        }
    } while (names.size.toLong() < count)
    return sources.ifEmpty { fail(Problem.EMPTY) }
}

internal suspend fun OpenListApi.downloadHome(session: Session, path: String, limit: Long): ByteArray {
    repeat(2) { index ->
        val url = homeLink(session, path)
        try {
            return http.read(Request.Builder().url(url).build(), limit, file = true)
        } catch (e: ConnectionFailure) {
            if (e.problem != Problem.SIGN_EXPIRED || index > 0) throw e
        }
    }
    fail(Problem.SIGN_EXPIRED)
}

// 冒号不在 v1 合法标识范围，避免同一站点同一库名与原网盘共享本机记录。
internal val LibraryScope.shortLibraryId: String?
    get() = libraryId.takeIf { it.startsWith("short:") }?.removePrefix("short:")?.takeIf(safeId::matches)

internal suspend fun OpenListApi.shortLibraryIds(session: Session): List<String> = try {
    CloudMediaResolver(this, session, homeShort = true).discover().map { it.marker.libraryId }
} catch (e: ConnectionFailure) {
    if (e.problem == Problem.MISSING) fail(Problem.EMPTY)
    throw e
}

internal suspend fun OpenListApi.checkHomeAccess(session: Session) {
    try {
        homeSources(session)
    } catch (e: ConnectionFailure) {
        // 家庭账号可能只获授权读取下载器备份，不要求同时开放个人媒体索引。
        if (e.problem !in setOf(Problem.EMPTY, Problem.MISSING, Problem.DENIED, Problem.RESPONSE)) throw e
        shortLibraryIds(session)
    }
}

internal class HomeConnection(private val store: KeystoreConnectionStore, private val transport: NasTransport) {
    val status get() = transport.status
    private var generation = 0L

    suspend fun clearLogin() = withContext(Dispatchers.IO) {
        synchronized(store) {
            generation++
            try { store.clear() } catch (_: Exception) { throw NasFailure(NasError.STORAGE) }
        }
    }

    private suspend fun <T> connect(site: String, block: suspend (OpenListApi) -> T): T {
        val root = parseSite(site)
        if (root.encodedPath != "/" || root.toString() != transport.savedSite()) fail(Problem.UNLOCK)
        return transport.withLease(root, NasUse.OPENLIST) { lease ->
            val api = OpenListApi(lease.client.newBuilder().callTimeout(45, TimeUnit.SECONDS).build())
            block(api).also { lease.guard() }
        }
    }

    suspend fun login(site: String, username: String, password: String) = withContext(Dispatchers.IO) {
        val started = synchronized(store) { generation }
        val session = connect(site) { api ->
            api.login(parseSite(site), username, password).also { api.checkHomeAccess(it) }
        }
        ensureActive()
        synchronized(store) {
            if (generation != started) fail(Problem.UNLOCK)
            try {
                store.write(SavedConnection(session, "home"))
                generation += 1
            } catch (_: Exception) {
                fail(Problem.STORAGE)
            }
        }
    }

    private suspend fun saved() = withContext(Dispatchers.IO) {
        val session = try { synchronized(store) { store.read()?.session } } catch (_: Exception) { fail(Problem.UNLOCK) }
        session?.takeIf { it.site.toString() == transport.savedSite() }
    }

    suspend fun scope(source: HomeSource): LibraryScope? = saved()?.let {
        LibraryScope(it.site.toString(), it.accountId, source.libraryId)
    }

    private suspend fun <T> authorized(
        scope: LibraryScope?, read: suspend (OpenListApi, Session) -> T,
    ): T {
        val ticket = synchronized(store) { generation }
        return try {
            val session = saved() ?: fail(Problem.UNLOCK)
            if (scope != null && (session.site.toString() != scope.site || session.accountId != scope.accountId))
                fail(Problem.UNLOCK)
            connect(session.site.toString()) { api ->
                if (ticket != synchronized(store) { generation }) fail(Problem.UNLOCK)
                val result = read(api, session)
                currentCoroutineContext().ensureActive()
                if (ticket != synchronized(store) { generation }) fail(Problem.UNLOCK)
                result
            }
        } catch (_: NasFailure) {
            fail(Problem.NETWORK)
        }
    }

    suspend fun shortLibraries(): List<String> = authorized(null) { api, session ->
        api.shortLibraryIds(api.recheck(session))
    }

    suspend fun shortScope(id: String): LibraryScope? {
        if (!safeId.matches(id)) return null
        return saved()?.let { LibraryScope(it.site.toString(), it.accountId, "short:$id") }
    }

    suspend fun shortCatalog(scope: LibraryScope, needs: (PublicCommit) -> Boolean): VideoCatalog? {
        val id = scope.shortLibraryId ?: fail(Problem.UNLOCK)
        return authorized(scope) { api, session ->
            CloudMediaResolver(api, api.recheck(session), homeShort = true).shortCatalog(id, needs)
        }
    }

    suspend fun shortCover(scope: LibraryScope, cover: Cover): ByteArray {
        val id = scope.shortLibraryId ?: fail(Problem.UNLOCK)
        cover.validate()
        return authorized(scope) { api, session ->
            api.downloadHome(session, "$HOME_BACKUP_ROOT/v1/$id/${cover.path}", cover.size).also {
                if (!cover.matches(it)) fail(Problem.DAMAGED)
            }
        }
    }

    suspend fun shortVideo(revision: HomeRevision, asset: Asset): HomeLink {
        val id = revision.scope.shortLibraryId ?: fail(Problem.UNLOCK)
        asset.checkCloudVideo(revision)
        return stream(revision.scope, "$HOME_BACKUP_ROOT/v1/$id/${asset.path}", asset.size)
    }

    suspend fun index(scope: LibraryScope) = authorized(scope) { api, session ->
        val source = scope.homeSource ?: fail(Problem.UNLOCK)
        api.recheck(session)
        if (source !in api.homeSources(session)) fail(Problem.DENIED)
        homeIndex(source) { path, limit -> api.downloadHome(session, path, limit) }
    }

    suspend fun cover(scope: LibraryScope, cover: Cover) = authorized(scope) { api, session ->
        val source = scope.homeSource ?: fail(Problem.UNLOCK)
        cover.checkHome(source)
        api.downloadHome(session, "/${cover.path}", cover.size).also {
            if (!cover.matches(it)) fail(Problem.DAMAGED)
        }
    }

    suspend fun video(revision: HomeRevision, asset: Asset): HomeLink {
        val scope = revision.scope
        val source = scope.homeSource ?: fail(Problem.UNLOCK)
        if (asset.localId != revision.localId || asset.role != "video" || asset.size <= 0 ||
            !safeRelative(asset.path).startsWith("${source.name}/")) fail(Problem.SIGNATURE)
        checkHomeVideo(asset.path)
        return stream(scope, "/${asset.path}", asset.size)
    }

    private fun stream(scope: LibraryScope, path: String, size: Long): HomeLink {
        val ranges = HomeRanges(size)
        return HomeLink(size) { start, end, deliver ->
            authorized(scope) { api, session ->
                val url = api.homeLink(session, path, size)
                prefetchHome(start, end, deliver) { offset, count -> ranges.read(api.http, url, offset, count) }
            }
        }
    }
}
