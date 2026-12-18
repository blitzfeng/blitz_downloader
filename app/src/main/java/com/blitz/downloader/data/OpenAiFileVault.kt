package com.blitz.downloader.data

import com.blitz.downloader.config.AiConnectionConfig
import com.blitz.downloader.llm.ImagePart
import com.blitz.downloader.llm.providers.OpenAiReferences
import com.blitz.downloader.llm.providers.ReferenceLease
import com.blitz.downloader.model.sha256
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class ManagedFile(
    val owner: String, val hash: String, val use: FileUse, val remote: RemoteFile,
    val temporary: Boolean = false,
    var removing: Boolean = false,
    var sourceIds: Set<String>? = null,
)

internal data class FileLedger(
    var owner: String = "",
    var enabled: Boolean = false,
    val files: MutableList<ManagedFile> = mutableListOf(),
    val pending: MutableMap<String, Long> = mutableMapOf(),
    val errors: MutableMap<String, String> = mutableMapOf(),
    var baseline: Map<String, String>? = null,
    var lastTransfer: String = "",
)

internal class UploadGrant(val owner: String, val use: FileUse, val hashes: Set<String>, val temporary: Boolean,
    val sourceId: String? = null)

internal fun account(key: String) = sha256("openai-files:$key")

/** 每次操作串行更新映射，引用计数只在进程内有效，退出后临时文件可直接回收。 */
internal class OpenAiFileVault(
    private val api: FileTransport,
    private val state: FileLedger,
    private val save: (FileLedger) -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) : OpenAiReferences {
    private val mutex = Mutex()
    init { state.files.filter { it.temporary }.forEach { it.removing = true } }
    private val holders = mutableMapOf<String, Int>()
    private fun usable(f: ManagedFile) = !f.removing && f.owner == state.owner &&
        (f.remote.expires?.let { it > now() + 120 } ?: (!f.temporary && (f.use == FileUse.THRESHOLD || f.use == FileUse.REFERENCE)))

    private fun bind(key: String) {
        val owner = account(key)
        if (state.owner != owner) {
            // 账号切换不能解除其他账号仍在使用的长期主样例。
            state.files.filter { it.use != FileUse.THRESHOLD }.forEach { it.removing = true }
            state.enabled = false
            state.owner = owner
            state.lastTransfer = ""
            state.errors.clear()
            save(state)
        }
    }

    private fun clean(key: String, videosOnly: Boolean = false, selected: ManagedFile? = null) {
        state.pending.entries.removeAll { it.value <= now() }
        state.files.removeAll { file ->
            when {
                selected != null && file !== selected -> false
                videosOnly && file.use == FileUse.REFERENCE -> false
                file.remote.expires?.let { it <= now() } == true -> true
                !file.removing || file.owner != account(key) || file.remote.id in holders -> false
                else -> runCatching { api.delete(key, file.remote.id) }.isSuccess
            }
        }
        save(state)
    }

    suspend fun inspect(key: String, live: Set<String>, baseline: Map<String,String>, acknowledge: Boolean = false,
                        remove: String? = null, disable: Boolean = false, cleanup: Boolean = false): FileLedger =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                bind(key)
                if (state.baseline == null || acknowledge) state.baseline = baseline
                if (disable) state.enabled = false
                state.files.filter { it.use == FileUse.REFERENCE && (disable || it.hash !in live || it.hash == remove) }
                    .forEach { it.removing = true }
                state.errors.keys.retainAll(live)
                save(state)
                if (cleanup || disable || remove != null) clean(key)
                state.copy(files = state.files.map { it.copy() }.toMutableList(),
                    errors = state.errors.toMutableMap(), pending = state.pending.toMutableMap())
            }
        }

    suspend fun sync(key: String, grant: UploadGrant, media: List<OpenAiMedia>,
                     current: suspend () -> Boolean) = withContext(Dispatchers.IO) {
        require(key.isNotBlank() && grant.owner == account(key))
        require(media.all { it.use == grant.use && it.hash in grant.hashes })
        require(grant.use != FileUse.THRESHOLD || !grant.temporary)
        require(grant.use != FileUse.COMPARISON || grant.temporary)
        mutex.withLock {
            check(current()) { "资料已变更，请重新核对" }
            bind(key)
            val start = System.nanoTime()
            val ttl = when {
                grant.temporary -> 3600
                grant.use == FileUse.THRESHOLD || grant.use == FileUse.REFERENCE -> null
                else -> 604800
            }
            var bytes = 0L
            var count = 0
            for (item in media.distinctBy { it.hash }) {
                ensureActive()
                if (!current()) break
                val existing = state.files.firstOrNull {
                    usable(it) && it.hash == item.hash && it.use == item.use && it.temporary == grant.temporary
                }
                if (existing != null) {
                    if (item.use == FileUse.REFERENCE) continue
                    // 复用前核对远端是否仍存在，仅明确删除后允许在本次许可内重传。
                    if (api.lookup(key,existing.remote.id) != null) continue
                    state.files.remove(existing)
                    save(state)
                    if (!current()) break
                }
                val token = grant.owner + ":" + item.use + ":" + item.hash
                state.pending[token] = ttl?.let { now() + it } ?: Long.MAX_VALUE
                save(state)
                try {
                    val remote = api.upload(key, item, ttl)
                    val file = ManagedFile(grant.owner, item.hash, item.use, remote, grant.temporary, removing = true,
                        sourceIds = grant.sourceId?.let { setOf(sha256(it)) })
                    state.files.add(file)
                    state.pending.remove(token)
                    state.errors.remove(item.hash)
                    count++
                    bytes += item.body.contentLength()
                    save(state)
                    ensureActive()
                    if (current()) {
                        file.removing = false
                        if (item.use == FileUse.REFERENCE) state.enabled = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val http = e.message?.takeIf { it.matches(Regex("HTTP [0-9]{3}")) }
                    if (http != null && http.startsWith("HTTP 4")) state.pending.remove(token)
                    state.errors[item.hash] = http ?: "上传结果未知，可能已上传"
                } finally {
                    if (grant.use == FileUse.REFERENCE) state.lastTransfer = "上传成功 $count 个 · 文件 $bytes B · ${(System.nanoTime()-start)/1000000} ms"
                    save(state)
                }
            }
            clean(key)
        }
    }

    suspend fun videoFiles(grant: UploadGrant, key: String): Map<String,String> = mutex.withLock {
        require(grant.owner == account(key) && grant.use != FileUse.REFERENCE)
        state.files.filter { it.owner == grant.owner && usable(it) && it.hash in grant.hashes &&
            it.use == grant.use && it.temporary == grant.temporary }.associate { it.hash to it.remote.id }
    }

    suspend fun hasReferences(key: String) = mutex.withLock {
        state.files.any { it.owner == account(key) && it.use == FileUse.REFERENCE }
    }

    suspend fun hasVideos(key: String) = mutex.withLock {
        state.files.any { it.owner == account(key) && it.use != FileUse.REFERENCE }
    }

    /** 无法访问本地文件时保留对应引用，避免将短暂的存储权限故障误判为删除。 */
    suspend fun reconcileVideos(key: String, sources: Map<String,String?>): Boolean = mutex.withLock {
        val owner = account(key)
        val known = sources.filterValues { it != null }.entries.groupBy({ it.value }, { sha256(it.key) })
        val unreadable = sources.filterValues { it == null }.keys.mapTo(mutableSetOf(),::sha256)
        for (file in state.files) {
            if (file.owner != owner || file.use == FileUse.REFERENCE || file.temporary || file.removing) continue
            val matches = known[file.hash].orEmpty().toSet()
            val unknown = file.sourceIds?.intersect(unreadable) ?: unreadable
            file.sourceIds = matches + unknown
            if (file.sourceIds.isNullOrEmpty()) file.removing = true
        }
        save(state)
        clean(key, videosOnly = true)
        state.files.any { it.owner == owner && it.use != FileUse.REFERENCE && it.removing }
    }

    /** 只删除用户确认过的那一份。即使内容相同，也不能删掉刷新后重新上传的新文件。 */
    suspend fun removeMainVideo(key: String, expected: ManagedFile) = withContext(Dispatchers.IO) {
        require(key.isNotBlank() && expected.owner == account(key))
        mutex.withLock {
            val target = state.files.singleOrNull { file ->
                file.owner == expected.owner && file.hash == expected.hash && file.remote.id == expected.remote.id &&
                    file.use == expected.use && file.use != FileUse.REFERENCE && !file.temporary && !file.removing
            } ?: return@withLock
            target.removing = true
            save(state)
            clean(key, selected = target)
        }
    }

    suspend fun clearVideos(key: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            state.files.filter { it.owner == account(key) && it.use != FileUse.REFERENCE }.forEach { it.removing = true }
            save(state)
            clean(key, videosOnly = true)
            state.files.count { it.owner == account(key) && it.use != FileUse.REFERENCE && it.removing }
        }
    }

    suspend fun releaseTemporary(grant: UploadGrant, key: String) = withContext(NonCancellable + Dispatchers.IO) {
        require(account(key) == grant.owner && grant.temporary)
        mutex.withLock {
            state.files.filter { it.owner == grant.owner && it.temporary && it.use == grant.use && it.hash in grant.hashes }
                .forEach { it.removing = true }
            clean(key)
        }
    }

    override suspend fun acquire(config: AiConnectionConfig, images: Map<Int, ImagePart>): ReferenceLease {
        if (images.isEmpty()) return ReferenceLease()
        val key = config.apiKey
        // 同步或清理可能需要联网，普通分析无需等待，直接内联本地图片。
        if (!mutex.tryLock()) return ReferenceLease()
        return try {
            if (!state.enabled || state.owner != account(key)) return ReferenceLease()
            val available = state.files.filter { usable(it) && it.use == FileUse.REFERENCE }.associateBy { it.hash }
            val ids = images.mapNotNull { (i, image) ->
                available[image.jpegBytes.digest()]?.let { i to it.remote.id }
            }.toMap()
            if (ids.isEmpty()) return ReferenceLease()
            val used = ids.values.toSet()
            used.forEach { holders[it] = (holders[it] ?: 0) + 1 }
            ReferenceLease(ids, invalidate = {
                withContext(NonCancellable + Dispatchers.IO) {
                    mutex.withLock {
                        state.files.filter { it.remote.id in used }.forEach { it.removing = true }
                        runCatching { save(state) }
                    }
                }
            }, release = {
                withContext(NonCancellable + Dispatchers.IO) {
                    mutex.withLock {
                        used.forEach { id ->
                            val left = (holders[id] ?: 1) - 1
                            if (left == 0) holders.remove(id) else holders[id] = left
                        }
                        if (state.files.any { it.removing && it.remote.id in used }) runCatching { clean(key) }
                    }
                }
            })
        } finally { mutex.unlock() }
    }
}
