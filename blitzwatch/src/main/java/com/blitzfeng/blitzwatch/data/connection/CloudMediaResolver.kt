package com.blitzfeng.blitzwatch.data.connection

import com.blitz.core.cloud.CloudV1
import com.blitz.core.cloud.InvalidPublication
import com.blitz.core.cloud.PublicCommit
import com.blitz.core.cloud.safeId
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

internal class CloudMediaResolver(private val api: OpenListApi, private val session: Session) {
    private suspend fun entries(path: String, directories: Boolean = true): List<String> {
        val names = HashSet<String>()
        val results = mutableListOf<String>()
        var total: Long? = null
        var page = 1
        do {
            currentCoroutineContext().ensureActive()
            val data = api.list(session, path, page++)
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
        if ("v1" !in entries("/")) fail(Problem.EMPTY)
        val candidates = mutableListOf<Candidate>()
        var damaged = false
        for (id in entries("/v1").filter(safeId::matches).sorted()) {
            val base = "/v1/$id"
            if ("commits" !in entries(base)) continue
            val markers = entries("$base/commits", directories = false).mapNotNull { name ->
                val match = markerName.matchEntire(name) ?: return@mapNotNull null
                val sequence = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                sequence to name
            }.sortedByDescending { it.first }.map { it.second }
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
                val bytes = api.file(session, "/v1/$id/commits/$name", MARKER_LIMIT)
                CloudV1.readCommit(id, name, bytes)
            } ?: continue
            return Candidate(commit, names.subList(index + 1, names.size), fallback = index > 0)
        }
        return null
    }

    suspend fun verify(candidate: Candidate): Publication {
        var current = candidate
        while (true) {
            val commit = current.marker
            val catalog = validOrNull {
                val path = "/v1/${commit.libraryId}/${commit.catalog.path}"
                val bytes = api.file(session, path, commit.catalog.size)
                currentCoroutineContext().ensureActive()
                CloudV1.readCatalog(commit, bytes)
            }
            if (catalog != null) return current.publication.copy(fallback = current !== candidate || current.fallback)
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
