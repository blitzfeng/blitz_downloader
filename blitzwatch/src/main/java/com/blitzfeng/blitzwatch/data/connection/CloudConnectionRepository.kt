package com.blitzfeng.blitzwatch.data.connection

import com.blitzfeng.blitzwatch.data.VideoCatalog
import com.blitzfeng.blitzwatch.data.library.Cover
import com.blitzfeng.blitzwatch.data.library.Asset
import com.blitzfeng.blitzwatch.data.library.HomeRevision
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class LibraryScope(val site: String, val accountId: Long, val libraryId: String)

internal class SavedConnection(val session: Session, id: String) {
    val scope = LibraryScope(session.site.toString(), session.accountId, id)
}

/** 只暴露可展示身份和受控读取操作。界面无须接触会话。 */
internal interface ConnectionCheck {
    val accountId: Long
    suspend fun discover(): List<Publication>
    suspend fun verify(libraryId: String): VerifiedConnection
}

internal class VerifiedConnection(
    val scope: LibraryScope,
    val publication: Publication,
    val probe: suspend () -> String? = { null },
    val save: suspend () -> Unit,
)

internal interface Connections {
    suspend fun restore(): LibraryScope?
    suspend fun login(site: String, username: String, password: String): ConnectionCheck
    suspend fun pairedLogin(input: com.blitzfeng.core.pairing.Candidate, beginCommit: () -> Boolean): ConnectionCheck =
        fail(Problem.UNLOCK)
    suspend fun recheck(saved: LibraryScope): ConnectionCheck
}

internal class CloudConnectionRepository(
    private val store: ConnectionStore,
    client: OpenListApi? = null,
) : Connections {
    private val api by lazy { client ?: OpenListApi(openListClient()) }
    private val writes = Mutex()
    private var generation = 0L
    private var handoff: VideoCatalog? = null

    /** 取出一次性校验结果，或用已保存身份重新读标记。网络读取不占用保存锁。 */
    suspend fun begin(scope: LibraryScope): LibraryRequest = writes.withLock {
        val saved = read()?.takeIf { it.scope == scope } ?: fail(Problem.UNLOCK)
        val request = generation
        val initial = handoff
        handoff = null
        LibraryRequest(scope, initial, {
            CloudMediaResolver(api, api.recheck(saved.session))
        }) { commit ->
            writes.withLock {
                if (request != generation || read()?.scope != scope) fail(Problem.UNLOCK)
                commit()
            }
        }
    }

    suspend fun playlistSession(scope: LibraryScope): PlaylistSession {
        val (original, ticket) = writes.withLock {
            (read()?.takeIf { it.scope == scope } ?: fail(Problem.UNLOCK)) to generation
        }
        val session = api.recheck(original.session)
        return PlaylistSession(PlaylistApi(api.http, session, scope.libraryId)) { block ->
            writes.withLock {
                if (generation != ticket || read()?.scope != scope) fail(Problem.UNLOCK)
                block()
            }
        }
    }

    private suspend fun read() = withContext(Dispatchers.IO) {
        try {
            store.read()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            fail(Problem.UNLOCK)
        }
    }

    override suspend fun restore() = read()?.scope

    suspend fun video(revision: HomeRevision, asset: Asset): VideoLink {
        val (session, request) = writes.withLock {
            val saved = read()?.takeIf { it.scope == revision.scope } ?: fail(Problem.UNLOCK)
            saved.session to generation
        }
        val link = withContext(Dispatchers.IO) { api.video(session, revision, asset) }
        writes.withLock { if (request != generation) fail(Problem.UNLOCK) }
        return link
    }

    suspend fun cover(scope: LibraryScope, cover: Cover): ByteArray {
        val (session, request) = writes.withLock {
            val saved = read()?.takeIf { it.scope == scope } ?: fail(Problem.UNLOCK)
            saved.session to generation
        }
        val bytes = api.cover(session, scope.libraryId, cover)
        writes.withLock { if (request != generation) fail(Problem.UNLOCK) }
        return bytes
    }

    override suspend fun login(site: String, username: String, password: String) = withContext(Dispatchers.IO) {
        checkSession(api.login(parseSite(site), username, password))
    }

    override suspend fun recheck(saved: LibraryScope) = withContext(Dispatchers.IO) {
        val original = read()?.takeIf { it.scope == saved } ?: fail(Problem.UNLOCK)
        checkSession(api.recheck(original.session))
    }

    override suspend fun pairedLogin(input: com.blitzfeng.core.pairing.Candidate, beginCommit: () -> Boolean): ConnectionCheck {
        val initial = writes.withLock { generation }
        return withContext(Dispatchers.IO) {
            val session = api.login(parseSite(input.site), input.username, input.password)
            checkSession(session) { initial == generation && beginCommit() }
        }
    }

    private fun checkSession(session: Session, canCommit: () -> Boolean = { true }): ConnectionCheck = object : ConnectionCheck {
        override val accountId = session.accountId
        private val resolver = CloudMediaResolver(api, session)
        private var candidates = emptyMap<String, Candidate>()

        override suspend fun discover() = withContext(Dispatchers.IO) {
            val found = resolver.discover()
            candidates = found.associateBy { it.marker.libraryId }
            found.map { it.publication }
        }

        override suspend fun verify(libraryId: String) = withContext(Dispatchers.IO) {
            val chosen = candidates[libraryId] ?: fail(Problem.MISSING)
            val (result, catalog) = resolver.verifiedCatalog(chosen)
            val connection = SavedConnection(session, result.libraryId)
            VerifiedConnection(connection.scope, result, { PlaylistApi(api.http, session, libraryId).probe() }) {
                writes.withLock {
                    // 写入成功和代次更替必须成对完成，即使页面此刻退出。
                    withContext(Dispatchers.IO + NonCancellable) {
                        try {
                            if (!canCommit()) fail(Problem.UNLOCK)
                            store.write(connection)
                            generation++
                            handoff = catalog
                        } catch (e: ConnectionFailure) {
                            throw e
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            fail(Problem.STORAGE)
                        }
                    }
                }
            }
        }
    }
}

internal class LibraryRequest(
    val scope: LibraryScope,
    private val initial: VideoCatalog?,
    private val resolver: suspend () -> CloudMediaResolver,
    val commitIfCurrent: suspend (suspend () -> Unit) -> Unit,
) {
    suspend fun load(needsCatalog: (com.blitz.core.cloud.PublicCommit) -> Boolean): VideoCatalog? {
        if (initial != null) return initial.takeIf { needsCatalog(it.commit) }
        val source = resolver()
        val marker = source.latest(scope.libraryId)
        return if (needsCatalog(marker)) source.read(marker) else null
    }
}


internal class PlaylistSession(val api: PlaylistApi, val guard: suspend (suspend () -> Unit) -> Unit)
