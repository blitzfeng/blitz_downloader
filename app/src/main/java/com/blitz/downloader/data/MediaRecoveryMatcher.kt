package com.blitz.downloader.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import com.blitz.downloader.data.db.RecoveryFile
import com.blitz.downloader.model.RecoveryDetail
import com.blitz.downloader.model.RecoveryNames
import com.blitz.downloader.model.RecoveryInputs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs

data class MatchChoice(val inputs: RecoveryInputs, val state: String, val method: String, val reason: String)

internal class MediaRecoveryMatcher(private val access: RecoveryMediaAccess, files: List<RecoveryFile>,
                          private val observed: Collection<RecoveryDetail> = emptyList(),
                          private val aliases: RecoveryAuthorAliases = RecoveryAuthorAliases()) {
    private val free = files.filterNot { it.referenced }
    private val media = free.filter { it.kind in setOf("VIDEO","IMAGE","LIVE") }
    private val byId = media.filter { it.awemeId != null }.groupBy { it.awemeId }
    private val videosByStem = media.filter { it.kind == "VIDEO" }.groupBy { RecoveryNames.exactStem(it.logicalPath) }
    private val covers = files.filter { it.kind == "COVER" }.groupBy { RecoveryNames.exactStem(it.logicalPath) }
    private val evidence = files.filter { it.kind == "EVIDENCE" }.groupBy { it.awemeId }
    private val legacyVideos by lazy { ListRecoveryIndex(media.filter { it.kind == "VIDEO" && it.awemeId == null }, aliases) }
    // 同一次扫描中，两条去话题后同名的作品可能竞争同一个视频。
    private val legacyClaims by lazy {
        buildMap<String, MutableList<RecoveryDetail>> {
            for (work in observed) if (work.mediaType == "video" && work.awemeId !in byId) {
                for (video in legacyVideos.videos(work)) getOrPut(video.logicalPath) { mutableListOf() }.add(work)
            }
        }
    }
    private val hashes = HashMap<String, Long?>()
    private val durations = RecoveryVideoDurations(access)
    private val frameCache = android.util.LruCache<String,List<Long>>(512)
    private val coversByHash by lazy { covers.values.flatten().filterNot { it.referenced }.mapNotNull { f -> imageHash(f)?.let { f to it } } }

    suspend fun choices(detail: RecoveryDetail): List<MatchChoice> {
        val direct = byId[detail.awemeId].orEmpty()
        if (direct.isNotEmpty()) {
            val albums = direct.filter { it.kind != "VIDEO" }.groupBy { it.groupKey }
            val videos = direct.filter { it.kind == "VIDEO" }
            val ambiguous = albums.size + videos.size > 1
            return videos.map { file ->
                val valid = !ambiguous && detail.mediaType == "video" && durations.fits(file, detail)
                candidate(file, if (valid) "READY" else "REVIEW", "文件名 ID", if (valid) "作品 ID、媒体类型与时长一致" else "有多个副本或类型、时长待核对")
            } + albums.values.map { group ->
                val ordered = group.sortedWith(compareBy<RecoveryFile> { it.ordinal ?: Int.MAX_VALUE }.thenBy { it.kind }.thenBy { it.logicalPath })
                val stills = ordered.filter { it.kind == "IMAGE" }
                val main = stills.firstOrNull() ?: ordered.first()
                MatchChoice(RecoveryInputs(main.logicalPath, ordered.map { it.logicalPath }, stills.firstOrNull()?.logicalPath),
                    "REVIEW","图集文件名","请核对图集顺序、缺页、重复图片及实况视频")
            }
        }
        val frames = evidence[detail.awemeId].orEmpty()
        val coverFrame = frames.firstOrNull { it.ordinal == 0 }
        val ref = coverFrame?.let(::imageHash)
        if (ref != null) {
            val ranked = coversByHash.map { (file, hash) -> file to java.lang.Long.bitCount(ref xor hash) }.sortedBy { it.second }
            val top = ranked.firstOrNull()
            if (top != null && top.second <= 8) {
                val separated = (ranked.getOrNull(1)?.second ?: 65) - top.second >= 6
                val plausible = ranked.takeWhile { it.second <= 8 && it.second - top.second < 6 }
                val choices = plausible.flatMap { (cover,distance) ->
                    videosByStem[RecoveryNames.exactStem(cover.logicalPath)].orEmpty().filter {
                        it.awemeId == null && aliases.accepts(it.logicalPath, detail)
                    }.map { file ->
                        val ready = separated && detail.mediaType == "video" && durations.fits(file,detail)
                        val item = candidate(file, if (ready) "READY" else "REVIEW", "本地封面", "封面哈希距离 $distance，请对照证据图")
                        item.copy(inputs = item.inputs.copy(cover = cover.logicalPath,evidence = listOf(coverFrame.logicalPath)))
                    }
                }.distinctBy { it.inputs.main }
                if (choices.isNotEmpty()) return choices
            }
        }
        if (detail.mediaType != "video") return emptyList()
        val exact = legacyVideos.videos(detail)
        if (exact.isNotEmpty()) {
            val fitting = exact.filter { durations.fits(it, detail) }
            return fitting.ifEmpty { exact }.map { file ->
                val namesakes = covers[RecoveryNames.exactStem(file.logicalPath)].orEmpty()
                val available = namesakes.filter { !it.referenced && (it.awemeId == null || it.awemeId == detail.awemeId) &&
                    access.readableCover(it.logicalPath) }.map { it.logicalPath }
                val cover = available.singleOrNull()?.takeIf { namesakes.size == 1 }
                val inputs = RecoveryInputs(file.logicalPath, listOf(file.logicalPath), cover, coverOptions = available)
                val reason = when {
                    fitting.isEmpty() -> "文件名吻合，时长缺失或不符"
                    fitting.size > 1 -> "多个同名视频的时长均吻合"
                    detail.author.isBlank() || detail.authorId.isBlank() || detail.createTime <= 0 -> "作品资料不完整"
                    legacyClaims[file.logicalPath].orEmpty().any { it.awemeId != detail.awemeId &&
                        (it.durationMs <= 0 || durations.fits(file, it)) } -> "多个作品可对应同一本地视频"
                    cover == null -> "缺少唯一可读的同名封面"
                    else -> null
                }
                MatchChoice(inputs, if (reason == null) "READY" else "REVIEW", "历史文件名",
                    reason ?: "历史文件名、时长与同名封面吻合")
            }
        }
        val naming = com.blitz.downloader.download.BatchDownloadCoordinator
        val authors = aliases.names(detail).map(naming::fileNameAuthor)
        val hints = listOf(naming.fileNameDescription(detail.description), detail.description)
            .map { it.take(8) }.filter(String::isNotBlank).distinct()
        val shortlist = media.asSequence().filter { it.kind == "VIDEO" && it.awemeId == null &&
            detail.author.isNotBlank() && aliases.accepts(it.logicalPath, detail) && authors.any(it.groupKey::contains) &&
            hints.any(it.groupKey::contains)
        }.take(6).toList()
        if (shortlist.isEmpty() || shortlist.size > 5) return emptyList()
        val proofs = frames.filter { it.ordinal != 0 }.mapNotNull { f -> imageHash(f)?.let { it to f } }.distinctBy { it.first }
        val ranked = shortlist.map { file ->
            currentCoroutineContext().ensureActive()
            val samples = if (proofs.size >= 2) sample(file) else emptyList()
            file to com.blitz.downloader.model.framePairScore(proofs.map { it.first },samples)
        }.sortedBy { it.second }
        return ranked.mapIndexed { i, (file, score) ->
            val ok = i == 0 && score <= 16 && (ranked.getOrNull(1)?.second ?: 129) - score >= 12 && durations.fits(file,detail)
            val item = candidate(file, if (ok) "READY" else "REVIEW", "本地抽帧", if (ok) "两张独立证据帧匹配" else "证据不足，请人工预览")
            item.copy(inputs = item.inputs.copy(evidence = proofs.map { it.second.logicalPath }))
        }
    }

    private fun candidate(f: RecoveryFile, state: String, method: String, reason: String) =
        MatchChoice(RecoveryInputs(f.logicalPath, listOf(f.logicalPath), covers[RecoveryNames.exactStem(f.logicalPath)]?.singleOrNull()?.takeUnless { it.referenced }?.logicalPath), state, method, reason)

    private suspend fun sample(file: RecoveryFile): List<Long> {
        frameCache.get(file.quickHash)?.let { return it }
        val result = access.withVideo(file) { reader ->
            val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            buildList {
                for (i in 1..12) {
                    currentCoroutineContext().ensureActive()
                    val time = duration * 1000 * i / 13
                    val frame = if (android.os.Build.VERSION.SDK_INT >= 27)
                        reader.getScaledFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST, 144, 128)
                    else reader.getFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST)
                    if (frame != null) try { add(dHash(frame)) } finally { frame.recycle() }
                }
            }
        }.orEmpty()
        frameCache.put(file.quickHash, result)
        return result
    }

    private fun imageHash(file: RecoveryFile): Long? {
        if (hashes.containsKey(file.logicalPath)) return hashes[file.logicalPath]
        val path = file.logicalPath
        val options = BitmapFactory.Options().also { it.inJustDecodeBounds = true }
        access.stream(path).use { BitmapFactory.decodeStream(it, null, options) }
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 256) options.inSampleSize *= 2
        val bmp = access.stream(path).use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        return try {
            val matrix = access.stream(path).use {
                val exif = ExifInterface(it)
                Matrix().apply { if (exif.isFlipped) postScale(-1f,1f); postRotate(exif.rotationDegrees.toFloat()) }
            }
            val oriented = Bitmap.createBitmap(bmp,0,0,bmp.width,bmp.height,matrix,true)
            try { dHash(oriented).also { hashes[path] = it } } finally { if (oriented !== bmp) oriented.recycle() }
        } finally { bmp.recycle() }
    }

    private fun dHash(bitmap: Bitmap): Long {
        val small = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
        fun gray(c: Int) = 299 * (c shr 16 and 255) + 587 * (c shr 8 and 255) + 114 * (c and 255)
        return try {
            var hash = 0L
            for (y in 0..7) for (x in 0..7) {
                hash = (hash shl 1) or if (gray(small.getPixel(x,y)) > gray(small.getPixel(x+1,y))) 1L else 0L
            }
            hash
        } finally { if (small !== bitmap) small.recycle() }
    }
}

internal class RecoveryVideoDurations(private val access: RecoveryMediaAccess) {
    private val durations = HashMap<String, Long>()

    /** null 表示已证实视频缺失，0 表示读不到有效时长。缺失不缓存，重试时重新探测。 */
    fun duration(file: RecoveryFile): Long? = try {
        durations.getOrPut(file.logicalPath) {
            access.withVideo(file) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0 } ?: 0
        }
    } catch (_: MissingRecoveryMedia) { null }

    fun fits(file: RecoveryFile, detail: RecoveryDetail): Boolean {
        val duration = duration(file) ?: return false
        return detail.durationMs > 0 && duration > 0 && abs(duration-detail.durationMs) <= maxOf(750, detail.durationMs / 50)
    }
}

private inline fun <T> RecoveryMediaAccess.withVideo(file: RecoveryFile, read: (MediaMetadataRetriever) -> T): T? {
    val retriever = MediaMetadataRetriever()
    return try {
        open(file.logicalPath).use { retriever.setDataSource(it.fileDescriptor); read(retriever) }
    } catch (e: RuntimeException) {
        if (e is kotlinx.coroutines.CancellationException || e is SecurityException) throw e
        null
    }
    finally { retriever.release() }
}
