package com.blitzfeng.blitzwatch.data.connection

import com.blitz.core.cloud.Item
import com.blitz.core.cloud.Label
import com.blitz.core.cloud.Member
import com.blitzfeng.blitzwatch.data.VideoCandidate
import com.blitzfeng.blitzwatch.data.library.Cover
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.ByteString.Companion.toByteString

// 冒号在 v1 的库 ID 中非法，两个协议即使共用一个站点和账号也不会命中同一个库。
internal enum class HomeSource(val title: String) {
    Collections("合集"), Media("家庭视频");
    val libraryId get() = "home:$name"
    val directory get() = name.lowercase()
    val base get() = ".blitz/indexes/$directory/"
}

internal val LibraryScope.homeSource get() = HomeSource.entries.find { it.libraryId == libraryId }
internal data class HomeIndex(val version: String, val digest: String, val size: Long, val videos: List<VideoCandidate>)
private const val INDEX_LIMIT = 16L * 1024 * 1024
private val uuid = Regex("[0-9a-f]{32}")
private val digest = Regex("[0-9a-f]{64}")
private val generated = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})""")
private val videoExtensions = setOf("mp4", "mov", "m4v", "mkv", "avi", "ts", "webm", "mpg", "mpeg", "flv", "wmv", "m2ts")

internal fun checkHomeVideo(path: String) {
    valid(safeRelative(path).substringAfterLast('.', "").lowercase() in videoExtensions)
}
private fun valid(ok: Boolean) { if (!ok) fail(Problem.DAMAGED) }

internal fun safeRelative(path: String): String {
    valid(path.none { it.isISOControl() || it in "\\:%?#;\uFFFD" } &&
        path.split('/').none { it.isEmpty() || it == "." || it == ".." })
    return path
}

internal fun Cover.checkHome(source: HomeSource) {
    valid(size in 1..INDEX_LIMIT && digest.matches(sha256) &&
        path == ".blitz/thumbnails/${source.directory}/$sha256.jpg")
}

private fun JsonObject.reference() = Cover(safeRelative(string("path")), string("sha256"),
    integer("bytes") ?: fail(Problem.DAMAGED)).also { valid(it.size in 1..INDEX_LIMIT && digest.matches(it.sha256)) }
private fun JsonObject.array(key: String) = get(key) as? JsonArray ?: fail(Problem.DAMAGED)
private fun JsonObject.previews(source: HomeSource, role: String = "cover"): Member? {
    val previews = array("previews")
    valid(previews.size() <= 2)
    return previews.map {
        val ref = it.asJsonObject.reference()
        ref.checkHome(source)
        Member(1, role, ref.path, ref.size, ref.sha256)
    }.firstOrNull()
}

/** 仅在全部分片、缺失项和合集关系通过校验后才交付候选。 */
internal suspend fun homeIndex(source: HomeSource, read: suspend (String, Long) -> ByteArray): HomeIndex {
    try {
        val raw = read("/${source.base}manifest.json", INDEX_LIMIT)
        valid(raw.size <= INDEX_LIMIT)
        val doc = parseResponse(raw)
        val revision = doc.string("revision")
        val count = doc.integer("count") ?: fail(Problem.DAMAGED)
        val parts = doc.array("parts")
        valid(doc.string("format") == "blitz.home" && doc.integer("schemaVersion") == 1L &&
            doc.string("sourceId") == source.name && uuid.matches(revision) && generated.matches(doc.string("generated")) &&
            parts.size() <= 10_000 && count in 0..parts.size() * 500L)
        val ids = hashSetOf<String>()
        val paths = hashSetOf<String>()
        val refs = hashSetOf<String>()
        val rows = linkedMapOf<String, Item>()
        for (entry in parts) {
            currentCoroutineContext().ensureActive()
            val ref = entry.asJsonObject.reference()
            valid(ref.path.startsWith("${source.base}$revision/") && refs.add(ref.path))
            val bytes = read("/${ref.path}", ref.size)
            valid(ref.matches(bytes))
            val part = parseDocument(bytes).asJsonArray
            valid(part.size() <= 500)
            for (element in part) {
                val row = element.asJsonObject
                val path = safeRelative(row.string("path"))
                val id = row.string("id")
                val version = row.string("version")
                val kind = row.string("kind")
                val size = row.integer("size") ?: fail(Problem.DAMAGED)
                val modified = row.integer("mtime") ?: fail(Problem.DAMAGED)
                valid(uuid.matches(id) && digest.matches(version) && size >= 0 && modified >= 0 &&
                    paths.add(path) && ids.add(id) && (kind == "video" || source == HomeSource.Media && kind == "image"))
                val cover = row.previews(source)
                val missing = if (row.has("missing")) row.boolean("missing") ?: fail(Problem.DAMAGED) else false
                if (missing || kind == "image") continue
                checkHomeVideo(path)
                val group = if (source == HomeSource.Media) path.substringBeforeLast('/', "")
                    else path.substringBefore('/')
                val title = if (row.has("title")) row.string("title") else ""
                val video = Member(1, "video", "${source.name}/$path", size, version)
                rows[path] = Item(id, group, emptyList(), "video", title.ifBlank { path.substringAfterLast('/') },
                    modified / 1_000_000, null, null, false, false, false, cover, listOf(video), null)
            }
        }
        valid(ids.size.toLong() == count)
        val albums = doc.getAsJsonObject("albums") ?: fail(Problem.DAMAGED)
        val videos = mutableListOf<VideoCandidate>()
        if (source == HomeSource.Collections) {
            for ((folder, entry) in albums.entrySet()) {
                valid('/' !in safeRelative(folder))
                val album = entry.asJsonObject
                val name = Label(folder, album.string("title").ifBlank { folder })
                val cover = if (album.has("previews")) album.previews(source, "album_cover") else null
                var first = true
                for (video in album.array("videos")) {
                    valid(video.asJsonPrimitive.isString && video.asString.startsWith("$folder/"))
                    val item = rows.remove(video.asString) ?: fail(Problem.DAMAGED)
                    if (item.members.single().size == 0L) continue
                    videos += VideoCandidate(item, name, emptyList(), cover.takeIf { first })
                    first = false
                }
            }
            valid(rows.isEmpty())
        } else {
            valid(albums.size() == 0)
            for (item in rows.values) if (item.members.single().size > 0) {
                videos += VideoCandidate(item, Label(item.authorKey, item.authorKey.ifEmpty { "根目录" }), emptyList())
            }
        }
        return HomeIndex(revision, raw.toByteString().sha256().hex(), raw.size.toLong(), videos)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: ConnectionFailure) {
        throw e
    } catch (_: Exception) {
        fail(Problem.DAMAGED)
    }
}
