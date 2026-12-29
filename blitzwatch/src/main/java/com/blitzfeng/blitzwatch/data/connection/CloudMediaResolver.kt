package com.blitzfeng.blitzwatch.data.connection

import com.blitz.core.cloud.CloudV1
import com.blitz.core.cloud.InvalidPublication
import com.blitz.core.cloud.PublicCommit
import com.blitz.core.cloud.safeId
import com.blitzfeng.blitzwatch.data.VideoCatalog
import com.blitzfeng.blitzwatch.data.readVideoCatalog
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// 独立对齐网页的完成标记读取上限，允许包含较大的附件引用扩展。
private const val MARKER_LIMIT = 16L * 1024 * 1024
private val markerName = Regex("""([1-9][0-9]{0,18})-[A-Za-z0-9_-]{1,80}\.json""")
private val resource = Regex("""/v1/[A-Za-z0-9_-]{1,80}/(commits/${markerName.pattern}|versions/[A-Za-z0-9_-]{1,80}/catalog\.json)""")

internal fun checkPublicResource(path: String) {
    if (!resource.matches(path)) fail(Problem.SIGNATURE)
}

internal data class Publication(
    val libraryId: String,
    val completedAt: Long,
    val sequence: Long,
    val fallback: Boolean,
)

internal class Candidate(val marker: PublicCommit, val older: List<String>, val fallback: Boolean) {
    val publication get() = Publication(marker.libraryId, marker.completedAt, marker.sequence, fallback)
}

internal const val HOME_BACKUP_ROOT = "/BlitzDownloader"

internal class CloudMediaResolver(
    private val api: OpenListApi, private val session: Session, private val homeShort: Boolean = false,
) {
    // 协议和完成标记内的路径始终相对 /v1；只有家庭只读账号需要站点根下的备份目录前缀。
    private fun remote(path: String) = if (homeShort) HOME_BACKUP_ROOT + path else path

    private suspend fun file(path: String, limit: Long): ByteArray {
        if (!homeShort) return api.file(session, path, limit)
        checkPublicResource(path)
        return api.downloadHome(session, remote(path), limit)
    }

    private suspend fun entries(path: String, directories: Boolean = true): List<String> {
        val names = HashSet<String>()
        val results = mutableListOf<String>()
        var total: Long? = null
        var page = 1
        do {
            currentCoroutineContext().ensureActive()
            val data = api.list(session, remote(path), page++)
            val count = data.integer("total") ?: fail(Problem.PAGING)
            if (count !in 0..100_000L || total != null && count != total) fail(Problem.PAGING)
            total = count
            val content = data.get("content") ?: fail(Problem.PAGING)
            if (count == 0L && content.isJsonNull) return emptyList()
            val rows = content as? JsonArray ?: fail(Problem.PAGING)
            if (rows.size() > 200 || names.size + rows.size() > count ||
                rows.size() == 0 && count != 0L
            ) fail(Problem.PAGING)
            for (row in rows) {
                val obj = row as? JsonObject ?: fail(Problem.PAGING)
                val name = obj.string("name")
                if (!names.add(name)) fail(Problem.PAGING)
                val isDir = obj.boolean("is_dir") ?: fail(Problem.PAGING)
                if (isDir == directories) results += name
            }
        } while (names.size.toLong() < count)
        return results
    }

    suspend fun discover(): List<Candidate> {
        if (!homeShort && "v1" !in entries("/")) fail(Problem.EMPTY)
        val candidates = mutableListOf<Candidate>()
        var damaged = false
        for (id in entries("/v1").filter(safeId::matches).sorted()) {
            val base = "/v1/$id"
            if ("commits" !in entries(base)) continue
            val markers = markers(id)
            if (markers.isEmpty()) continue
            val latest = marker(id, markers)
            if (latest == null) damaged = true else candidates += latest
        }
        if (candidates.isEmpty()) fail(if (damaged) Problem.DAMAGED else Problem.EMPTY)
        return candidates
    }

    private suspend fun marker(id: String, names: List<String>): Candidate? {
        for ((index, name) in names.withIndex()) {
            val commit = validOrNull {
                val bytes = file("/v1/$id/commits/$name", MARKER_LIMIT)
                CloudV1.readCommit(id, name, bytes)
            } ?: continue
            return Candidate(commit, names.subList(index + 1, names.size), fallback = index > 0)
        }
        return null
    }

    // 首次发现与日常检查共用身份检查。序号和版本 ID 必须一一对应，冲突不允许回退。
    private suspend fun markers(id: String): List<String> {
        if (!safeId.matches(id)) fail(Problem.SIGNATURE)
        val names = entries("/v1/$id/commits", directories = false)
        val sequences = sortedMapOf<Long, String>(reverseOrder())
        val versions = mutableSetOf<String>()
        for (name in names) {
            val match = markerName.matchEntire(name) ?: continue
            val sequence = match.groupValues[1].toLongOrNull() ?: fail(Problem.DAMAGED)
            if (sequences.put(sequence, name) != null || !versions.add(name.substringAfter('-'))) fail(Problem.REVISION)
        }
        return sequences.values.toList()
    }

    suspend fun shortCatalog(id: String, needs: (PublicCommit) -> Boolean): VideoCatalog? {
        check(homeShort)
        val names = markers(id)
        if (names.isEmpty()) fail(Problem.EMPTY)
        val candidate = marker(id, names) ?: fail(Problem.DAMAGED)
        return verifiedIfNeeded(candidate, needs)?.second
    }

    suspend fun latest(id: String): PublicCommit {
        val selected = markers(id).firstOrNull() ?: fail(Problem.EMPTY)
        return marker(id, listOf(selected))?.marker ?: fail(Problem.DAMAGED)
    }

    suspend fun read(commit: PublicCommit): VideoCatalog {
        val path = "/v1/${commit.libraryId}/${commit.catalog.path}"
        val bytes = file(path, commit.catalog.size)
        currentCoroutineContext().ensureActive()
        return try {
            readVideoCatalog(commit, bytes)
        } catch (_: InvalidPublication) {
            fail(Problem.DAMAGED)
        }
    }

    suspend fun verify(candidate: Candidate): Publication = verifiedCatalog(candidate).first

    suspend fun verifiedCatalog(candidate: Candidate): Pair<Publication, VideoCatalog> =
        requireNotNull(verifiedIfNeeded(candidate) { true })

    private suspend fun verifiedIfNeeded(
        candidate: Candidate, needs: (PublicCommit) -> Boolean,
    ): Pair<Publication, VideoCatalog>? {
        var current = candidate
        while (true) {
            val commit = current.marker
            // 每次回退都先与本地已确认版本比对，禁止用低版本覆盖本机索引。
            if (!needs(commit)) return null
            val catalog = validOrNull { read(commit) }
            if (catalog != null) return current.publication.copy(fallback = current !== candidate || current.fallback) to catalog
            current = marker(commit.libraryId, current.older) ?: fail(Problem.DAMAGED)
        }
    }

    // 只有内容明确损坏才可尝试较早发布。授权、缺失和断网均结束本轮。
    private inline fun <T> validOrNull(read: () -> T): T? = try {
        read()
    } catch (_: InvalidPublication) {
        null
    } catch (e: ConnectionFailure) {
        if (e.problem != Problem.DAMAGED) throw e
        null
    }
}
