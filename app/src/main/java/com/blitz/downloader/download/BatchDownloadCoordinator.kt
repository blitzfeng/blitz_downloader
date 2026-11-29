package com.blitz.downloader.download

import android.content.ContentValues
import android.content.Context
import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.blitz.downloader.model.VideoItemUiModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.security.MessageDigest

/**
 * 列表批量下载：仅处理 [VideoItemUiModel.isSelected] 且 [VideoItemUiModel.downloadUrl] 非空的项；
 * 并发、[retryAttempts] 与 F2 `f2/dl/base_downloader.py` 中单次 range 请求循环（`retry_attempts = 3`）对齐；
 * F2 该处重试循环内无 `asyncio.sleep`，失败重试前仅加极短退避以缓解瞬时断连。
 *
 * 保存目录：`Download/bDouyin/videos`（视频）/ `Download/bDouyin/images`（图集）。
 */
object BatchDownloadCoordinator {

    private const val TAG = "BatchDownload"

    private const val NO_MEDIA_FILE_NAME = ".nomedia"

    /** 根子目录：`Download/bDouyin` */
    const val RELATIVE_DOWNLOAD_SUBDIR: String = "bDouyin"

    /** 视频子目录：`Download/bDouyin/videos` */
    const val VIDEO_SUBDIR: String = "$RELATIVE_DOWNLOAD_SUBDIR/videos"

    /** 图片子目录：`Download/bDouyin/images` */
    const val IMAGE_SUBDIR: String = "$RELATIVE_DOWNLOAD_SUBDIR/images"

    /**
     * 封面缩略图子目录：`Download/bDouyin/covers`。
     * 视频封面在主体下载时一并保存；图集封面直接复用第一张图片路径，不重复写入。
     */
    const val COVER_SUBDIR: String = "$RELATIVE_DOWNLOAD_SUBDIR/covers"

    /**
     * 封面目录的**绝对路径**：`<外部存储>/Download/bDouyin/covers`。
     *
     * [COVER_SUBDIR] 只是相对片段，`File(COVER_SUBDIR)` 会相对进程工作目录（Android 上是 `/`）
     * 解析成 `/bDouyin/covers`，写不进去还会被静默吞掉——调用方一律用这个方法拿目录。
     *
     * **不要给这个目录加 `.nomedia`**（API 29+ 上）。已实测过，会把封面弄坏：
     * 封面是用 [MediaStore.Downloads] 写进去的，管理页却是用**直接文件路径**读回来
     * （`ManageGridAdapter` 喂给 Coil），而 Manifest 里既无 `MANAGE_EXTERNAL_STORAGE`
     * 也无 `requestLegacyExternalStorage`，这条读路径靠的是 `READ_MEDIA_IMAGES`。
     * 一旦目录里有 `.nomedia`，MediaProvider 重扫后会把这些行的 `media_type` 置为 NONE，
     * 它们就不再算「图片」，`READ_MEDIA_IMAGES` 不再覆盖 —— 只剩 owner 应用能访问，
     * 而实测设备上 `owner_package_name` 早已是 NULL（历史换签名导致，固定签名也追不回来），
     * 于是管理页封面整片变占位图。
     *
     * 代价是封面会出现在相册类 App 里（插进 Downloads 集合并不能避开，见
     * [downloadCoverViaMediaStoreDownloads] 的说明）。要根治得把封面挪到 App 专属目录
     * （`getExternalFilesDir`），那样根本不进 MediaStore，读也不需要任何权限。
     */
    fun coversDir(): File = downloadsSubDir(COVER_SUBDIR)

    /**
     * 把 [VIDEO_SUBDIR] / [IMAGE_SUBDIR] / [COVER_SUBDIR] 这类相对片段解析成绝对目录。
     * 全 App 只此一份实现，`util.MediaVisibilityManager` 也走它，避免两处拼路径拼出分歧。
     */
    fun downloadsSubDir(subDir: String): File {
        @Suppress("DEPRECATION")
        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return File(base, subDir)
    }

    /** 与 F2 `base_downloader.py` 中 `retry_attempts = 3` 一致。 */
    const val DEFAULT_MAX_RETRIES: Int = 3

    /** 同时下载任务数上限（移动端略保守）。 */
    const val DEFAULT_MAX_CONCURRENT: Int = 3

    /** 单次下载任务的内部结果（主文件路径 + 封面路径）。 */
    private data class DownloadOutcome(
        val filePath: String,
        val coverPath: String,
    )

    data class BatchResult(
        val total: Int,
        val success: Int,
        val failed: Int,
        /** HTTP 写入成功、可写入本地库的 [VideoItemUiModel]（与 success 数量一致）。 */
        val succeededItems: List<VideoItemUiModel> = emptyList(),
        /**
         * 各成功项的主文件可读路径（awemeId → 路径字符串）。
         * 视频为完整文件路径；图集为第一张图的路径。
         */
        val succeededPaths: Map<String, String> = emptyMap(),
        /**
         * 各成功项的封面本地路径（awemeId → 路径字符串）。
         * 视频封面保存在 `covers/` 子目录；图集封面等于 [succeededPaths] 中对应值（第一张图）。
         * 封面下载为尽力而为，失败时该项为空字符串。
         */
        val succeededCovers: Map<String, String> = emptyMap(),
    )

    /**
     * @param items 当前列表中的项（调用方传入快照，通常含仅选中项）；视频与图集均支持。
     */
    suspend fun downloadSelected(
        context: Context,
        items: List<VideoItemUiModel>,
        maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
        maxRetries: Int = DEFAULT_MAX_RETRIES,
        onItemDone: ((done: Int, total: Int, success: Boolean) -> Unit)? = null,
    ): BatchResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val videoTargets = items.filter { it.isSelected && !it.isPhoto && !it.downloadUrl.isNullOrBlank() }
        // 图集只下用户在选图弹窗里勾中的那几张（未做子选择时 downloadImageUrls 即全部）
        val photoTargets = items.filter { it.isSelected && it.isPhoto && it.downloadImageUrls.isNotEmpty() }
        val total = videoTargets.size + photoTargets.size
        if (total == 0) {
            return@withContext BatchResult(total = 0, success = 0, failed = 0, succeededItems = emptyList())
        }
        val sem = Semaphore(maxConcurrent.coerceAtLeast(1))
        // 每完成一项（成功/失败）就回调一次，供前台服务更新通知栏进度。
        val doneCounter = AtomicInteger(0)
        fun reportDone(success: Boolean) {
            onItemDone?.invoke(doneCounter.incrementAndGet(), total, success)
        }

        // item to DownloadOutcome-or-null
        val videoPairs = coroutineScope {
            videoTargets.map { item ->
                async {
                    val outcome = sem.withPermit {
                        val url = item.downloadUrl!!
                        val base = buildFileNameBase(item)
                        val filePath = downloadToMediaStoreWithRetries(
                            app = app,
                            videoUrl = url,
                            displayName = "$base.mp4",
                            maxRetries = maxRetries,
                        )
                        if (filePath == null) {
                            null
                        } else {
                            // 封面：尽力而为，不计入成功/失败统计
                            val coverPath = if (!item.coverUrl.isNullOrBlank()) {
                                val ext = extractImageExtension(item.coverUrl)
                                downloadCoverBestEffort(app, item.coverUrl, "$base.$ext")
                            } else ""
                            DownloadOutcome(filePath = filePath, coverPath = coverPath)
                        }
                    }
                    reportDone(outcome != null)
                    item to outcome
                }
            }.awaitAll()
        }

        val photoPairs = coroutineScope {
            photoTargets.map { item ->
                async {
                    val outcome = sem.withPermit {
                        val firstImagePath = downloadPhotoGalleryWithRetries(
                            app = app,
                            item = item,
                            maxRetries = maxRetries,
                        )
                        // 图集封面直接复用第一张图，不重复下载
                        if (firstImagePath == null) null
                        else DownloadOutcome(filePath = firstImagePath, coverPath = firstImagePath)
                    }
                    reportDone(outcome != null)
                    item to outcome
                }
            }.awaitAll()
        }

        val allPairs = videoPairs + photoPairs
        val succeededPairs = allPairs.filter { it.second != null }
        val succeededItems = succeededPairs.map { it.first }
        val succeededPaths = succeededPairs.associate { (item, o) -> item.id to o!!.filePath }
        val succeededCovers = succeededPairs.associate { (item, o) -> item.id to o!!.coverPath }
        val ok = succeededItems.size
        BatchResult(
            total = total,
            success = ok,
            failed = allPairs.size - ok,
            succeededItems = succeededItems,
            succeededPaths = succeededPaths,
            succeededCovers = succeededCovers,
        )
    }

    /**
     * 下载图集中**待下载的**图片（[VideoItemUiModel.downloadImageUrls]，用户选图后可能只是其中几张）；
     * 全部成功才视为整体成功（与视频重试逻辑对齐）。
     * 文件名：`{作者}_{描述}_{作品ID}_{序号}.jpg`（序号从 01 起，两位补零）。
     *
     * 序号按**实际下载的这几张**连续编号，而不是沿用原图集里的下标——`_01` 必须存在，
     * 因为入库的 `filePath` 就是第一张图，`ImageViewerActivity.findImageSet` 与导出时的
     * 兄弟文件扫描都依赖 `base_\d+` 这套连续命名。
     *
     * @return 第一张图片的存储路径（供数据库记录），任意一张失败则返回 null。
     */
    private suspend fun downloadPhotoGalleryWithRetries(
        app: Context,
        item: VideoItemUiModel,
        maxRetries: Int,
    ): String? {
        val base = buildFileNameBase(item)
        val urls = item.downloadImageUrls
        val videoUrls = item.downloadImageVideoUrls   // 与 urls 一一对应；动图项非空、静态图 null
        val total = urls.size
        var firstPath: String? = null
        var allOk = true
        for (idx in urls.indices) {
            val url = urls[idx]
            val ext = extractImageExtension(url)
            val seq = (idx + 1).toString().padStart(2, '0')
            val displayName = "${base}_$seq.$ext"
            val path = downloadImageToMediaStoreWithRetries(
                app = app,
                imageUrl = url,
                displayName = displayName,
                maxRetries = maxRetries,
                index = idx,
                total = total,
            )
            if (path == null) allOk = false
            if (idx == 0) firstPath = path

            // 实况图：静态封面之外再下同基名同序号的 mp4（`base_NN.mp4`）。
            // best-effort：mp4 失败只告警、不判整体失败——封面成功即该张可看（退化为静图），
            // 浏览页 findImageSet 靠磁盘上有没有这个 mp4 兄弟文件决定播不播。
            val videoUrl = videoUrls.getOrNull(idx)
            if (!videoUrl.isNullOrBlank()) {
                val mp4Name = "${base}_$seq.mp4"
                val mp4Path = downloadImageToMediaStoreWithRetries(
                    app = app,
                    imageUrl = videoUrl,
                    displayName = mp4Name,
                    maxRetries = maxRetries,
                    index = idx,
                    total = total,
                )
                if (mp4Path == null) {
                    Log.w(TAG, "live-photo mp4 download failed (cover kept as static): $mp4Name")
                }
            }
        }
        return if (allOk) firstPath else null
    }

    /**
     * @return 文件的可读存储路径（如 `Download/bDouyin/images/xxx.jpg`），失败返回 null。
     */
    private suspend fun downloadImageToMediaStoreWithRetries(
        app: Context,
        imageUrl: String,
        displayName: String,
        maxRetries: Int,
        index: Int,
        total: Int,
    ): String? {
        val attempts = maxRetries.coerceAtLeast(1)
        repeat(attempts) { attempt ->
            if (attempt > 0) {
                delay(retryDelayMsForAttemptAfterFailure(attempt - 1))
            }
            val path = runCatching {
                downloadImageToMediaStoreOnce(app, imageUrl, displayName)
            }.getOrNull()
            if (path != null) return path
            Log.w(TAG, "image download failed attempt ${attempt + 1}/$attempts [$index/$total]: $displayName")
        }
        return null
    }

    /**
     * @return 文件的可读存储路径（如 `Download/bDouyin/images/xxx.jpg`），失败抛出异常或返回 null。
     *
     * 使用 [MediaStore.Downloads] 集合（与视频相同）以保证在所有 Android 10+ 设备上可写入。
     * MIME type 保留图片类型，文件管理器/相册可按类型识别。
     */
    private fun downloadImageToMediaStoreOnce(
        app: Context,
        imageUrl: String,
        displayName: String,
    ): String? {
        val resolver = app.contentResolver
        val relativeDir = "${Environment.DIRECTORY_DOWNLOADS}/$IMAGE_SUBDIR"
        // 同一目录既写图片也写实况图 mp4，MIME 按扩展名区分。
        val mimeType = when {
            displayName.endsWith(".mp4", ignoreCase = true) -> "video/mp4"
            displayName.endsWith(".webp", ignoreCase = true) -> "image/webp"
            displayName.endsWith(".png", ignoreCase = true) -> "image/png"
            else -> "image/jpeg"
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relativeDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val collection: Uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { outStream ->
                val conn = URL(imageUrl).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                DouyinVideoHttp.applyCdnHeaders(conn)
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "CDN HTTP $code for image $displayName url=${imageUrl.take(96)}…")
                    conn.disconnect()
                    resolver.delete(uri, null, null)
                    return null
                }
                conn.inputStream.use { input -> input.copyTo(outStream) }
                conn.disconnect()
            } ?: run {
                resolver.delete(uri, null, null)
                return null
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            storedDownloadPath(resolver, uri)
        } catch (e: Exception) {
            Log.e(TAG, "image download error: $displayName", e)
            try { resolver.delete(uri, null, null) } catch (_: Exception) { }
            null
        }
    }

    /** 从图片 URL 中提取扩展名（webp / jpeg → jpg），默认返回 `jpg`。 */
    internal fun extractImageExtension(url: String): String {
        val path = url.substringBefore("?").trimEnd('/')
        return when {
            path.endsWith(".webp", ignoreCase = true) -> "webp"
            path.endsWith(".jpeg", ignoreCase = true) -> "jpg"
            path.endsWith(".jpg", ignoreCase = true) -> "jpg"
            path.endsWith(".png", ignoreCase = true) -> "png"
            else -> "jpg"
        }
    }

    /**
     * 尽力下载封面缩略图到 `Download/bDouyin/covers/` 目录；失败不抛异常、不影响主体下载。
     *
     * 封面**不应出现在相册类 App** 中，靠的是目录里的 `.nomedia`（见 [createNoMediaFile]）：
     * - API 29+：写入 [MediaStore.Downloads]。注意**插进 Downloads 集合并不足以避开相册**——
     *   MediaStore 只是把 `is_download` 置 1，`media_type` 仍按 MIME 判成 IMAGE，
     *   查 `MediaStore.Images` 的相册 App 照样看得到（实测 `relative_path=Download/bDouyin/covers/`
     *   的行确实出现在 Images 集合里）。真正让它隐身的是 `.nomedia`。
     * - API 24–28：通过 [File] API 直接写文件，首次建目录时一并放 `.nomedia`。
     *
     * @return 成功时的可读路径；失败返回空字符串。
     */
    private fun downloadCoverBestEffort(app: Context, coverUrl: String, displayName: String): String =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                downloadCoverViaMediaStoreDownloads(app, coverUrl, displayName)
            } else {
                downloadCoverViaFileApi(coverUrl, displayName)
            }
        }.getOrDefault("")

    /** API 29+：写入 MediaStore.Downloads，相册 App 不索引此集合，文件不会出现在相册中。 */
    private fun downloadCoverViaMediaStoreDownloads(
        app: Context,
        coverUrl: String,
        displayName: String,
    ): String {
        val resolver = app.contentResolver
        val relativeDir = "${Environment.DIRECTORY_DOWNLOADS}/$COVER_SUBDIR"
        val mimeType = if (displayName.endsWith(".webp", ignoreCase = true)) "image/webp" else "image/jpeg"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relativeDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val collection: Uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: return ""
        return try {
            resolver.openOutputStream(uri)?.use { outStream ->
                fetchUrlToStream(coverUrl) { input -> input.copyTo(outStream) }
                    ?: run {
                        resolver.delete(uri, null, null)
                        return ""
                    }
            } ?: run {
                resolver.delete(uri, null, null)
                return ""
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            storedDownloadPath(resolver, uri)
        } catch (e: Exception) {
            Log.w(TAG, "cover download (Downloads) failed: $displayName", e)
            try { resolver.delete(uri, null, null) } catch (_: Exception) { }
            ""
        }
    }
    /**
     * 在 [directory] 放 `.nomedia`，阻止相册类 App 索引该目录。
     *
     * **当前唯一调用方是 API 24–28 的 [downloadCoverViaFileApi]**，那里没有分区存储、
     * 读文件靠 `READ_EXTERNAL_STORAGE` 而不看 MediaStore 的 `media_type`，所以隐藏目录不会
     * 反噬自己。API 29+ 千万别调它读封面的目录，原因见 [coversDir]。
     *
     * 失败只记日志、不抛。
     *
     * @return 仅当本次调用**真正创建**了文件时返回 true；已存在或失败都返回 false。
     */
    fun createNoMediaFile(directory: File): Boolean {
        if (!directory.exists() && !directory.mkdirs()) {
            Log.w(TAG, "create .nomedia: mkdirs failed for ${directory.absolutePath}")
            return false
        }
        val noMediaFile = File(directory, NO_MEDIA_FILE_NAME)
        if (noMediaFile.exists()) return false
        return try {
            noMediaFile.createNewFile()
        } catch (e: IOException) {
            Log.w(TAG, "create .nomedia failed: ${noMediaFile.absolutePath}", e)
            false
        }
    }

    /**
     * API 24–28：通过 [File] API 写文件，并在 covers 目录中创建 `.nomedia`，
     * 阻止媒体扫描器索引该目录（文件不会出现在相册中）。
     * `WRITE_EXTERNAL_STORAGE`（maxSdkVersion=28）权限已在 Manifest 中声明。
     */
    private fun downloadCoverViaFileApi(
        coverUrl: String,
        displayName: String,
    ): String {
        val coversDir = coversDir()
        // mkdirs 与 .nomedia 都收敛在这里，路径口径与冷启动那次调用完全一致
        createNoMediaFile(coversDir)
        val outFile = File(coversDir, displayName)
        return try {
            outFile.outputStream().use { outStream ->
                fetchUrlToStream(coverUrl) { input -> input.copyTo(outStream) }
                    ?: run {
                        outFile.delete()
                        return ""
                    }
            }
            outFile.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "cover download (File) failed: $displayName", e)
            outFile.delete()
            ""
        }
    }

    /**
     * 打开 HTTP 连接并在 [block] 中消费响应流；返回 [block] 的结果，HTTP 非 2xx 或异常时返回 null。
     */
    private inline fun <T> fetchUrlToStream(url: String, block: (java.io.InputStream) -> T): T? {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        DouyinVideoHttp.applyCdnHeaders(conn)
        return try {
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return null
            }
            conn.inputStream.use { block(it) }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * `{作者昵称}_{去掉#话题后的描述}_{作品ID}.mp4`，无描述时省略描述部分。
     */
    internal fun buildFileName(item: VideoItemUiModel): String = "${buildFileNameBase(item)}.mp4"

    internal const val MAX_FILE_NAME_BASE_BYTES = 200

    /**
     * 将字符串安全截断至不超过 [maxBytes] 个 UTF-8 字节，
     * 避免切断多字节 UTF-8 字符或 UTF-16 Surrogate Pair（如 Emoji 表情）。
     */
    internal fun truncateUtf8Bytes(str: String, maxBytes: Int): String {
        if (str.isEmpty() || maxBytes <= 0) return ""
        val bytes = str.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return str

        var low = 0
        var high = str.length
        var best = ""
        while (low <= high) {
            val mid = (low + high) ushr 1
            val sub = str.substring(0, mid)
            if (sub.toByteArray(Charsets.UTF_8).size <= maxBytes) {
                best = sub
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (best.isNotEmpty() && best.last().isHighSurrogate()) {
            best = best.dropLast(1)
        }
        return best
    }

    /**
     * 无扩展名的基础文件名，图集各张图在其后追加 `_{序号}.{ext}`。
     * 作品 ID 后缀始终保留，截断仅作用于作者和描述，避免长标题截掉身份标识。
     * 针对 Linux / Android 文件系统单个文件名最大 255 字节（NAME_MAX）的限制，
     * 此处限制基础名不超过 [MAX_FILE_NAME_BASE_BYTES]（200）个 UTF-8 字节，为扩展名及序号预留空间。
     */
    internal fun buildFileNameBase(item: VideoItemUiModel): String {
        require(item.id.isNotBlank()) { "下载作品缺少 ID" }
        val user = fileNameAuthor(item.authorNickname)
        val descClean = fileNameDescription(item.descRaw)
        val identity = if (item.id.length <= 64 && item.id.all { it in '0'..'9' }) {
            item.id
        } else {
            MessageDigest.getInstance("SHA-256").digest(item.id.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
        val suffix = "_$identity"
        val prefix = if (descClean.isBlank()) user else "${user}_${descClean}"
        val remainingBytes = MAX_FILE_NAME_BASE_BYTES - suffix.toByteArray(Charsets.UTF_8).size
        val truncated = truncateUtf8Bytes(prefix, remainingBytes).trimEnd('_', ' ')
        return "${truncated.ifBlank { "media" }}$suffix"
    }

    /**
     * 去掉 `#xxx`、`＃xxx` 等形式的话题标签，并折叠空白。
     *
     * 标签体用 `*` 而非 `+`：形如 `"#短发控#"` 这种首尾都带 `#` 的写法，标签体在第二个
     * `#` 处已经结束，此时只允许「零个」非井号字符也要能吃掉这个孤立的收尾 `#`——用 `+`
     * 会漏掉它，导致 descClean 残留一个孤立 `#`（非空），不会触发下面的 videoId 回退，
     * 同一作者名下这类作品会因文件名相同而互相覆盖。
     */
    internal fun stripHashtagTopics(raw: String): String =
        Regex("[#＃][^\\s#＃]*").replace(raw, " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    internal fun fileNameAuthor(nickname: String): String =
        sanitizeFileNameBase(nickname.trim()).ifBlank { "user" }.take(40)

    internal fun fileNameDescription(desc: String): String =
        sanitizeFileNameBase(stripHashtagTopics(desc.trim())).take(80)

    internal fun sanitizeFileNameBase(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_").trim()

    /**
     * F2：最多 3 次尝试；重试前退避（毫秒）——F2 源码无显式 sleep，此处为 0 / 短 / 略长 阶梯，避免忙等。
     */
    internal fun retryDelayMsForAttemptAfterFailure(attemptIndex: Int): Long = when (attemptIndex) {
        0 -> 0L
        1 -> 200L
        else -> 500L
    }

    /**
     * @return 文件的可读存储路径（如 `Download/bDouyin/videos/xxx.mp4`），失败返回 null。
     */
    private suspend fun downloadToMediaStoreWithRetries(
        app: Context,
        videoUrl: String,
        displayName: String,
        maxRetries: Int,
    ): String? {
        val attempts = maxRetries.coerceAtLeast(1)
        repeat(attempts) { attempt ->
            if (attempt > 0) {
                delay(retryDelayMsForAttemptAfterFailure(attempt - 1))
            }
            val path = runCatching { downloadToMediaStoreOnce(app, videoUrl, displayName) }.getOrNull()
            if (path != null) return path
            Log.w(TAG, "download failed attempt ${attempt + 1}/$attempts: $displayName")
        }
        return null
    }

    /**
     * @return 文件的可读存储路径（如 `Download/bDouyin/videos/xxx.mp4`），失败抛出异常或返回 null。
     *
     * 使用 [MediaStore.Downloads] 集合（与原始实现一致），避免部分设备对
     * [MediaStore.Video.Media] + `Download/` 路径的组合拒绝 insert。
     * MIME type 保留 `video/mp4`，媒体播放器可正确识别。
     */
    private fun downloadToMediaStoreOnce(
        app: Context,
        videoUrl: String,
        displayName: String,
    ): String? {
        val resolver = app.contentResolver
        val relativeDir = "${Environment.DIRECTORY_DOWNLOADS}/$VIDEO_SUBDIR"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
            put(MediaStore.Downloads.RELATIVE_PATH, relativeDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: return null

        return try {
            resolver.openOutputStream(uri)?.use { outStream ->
                val conn = URL(videoUrl).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 20_000
                conn.readTimeout = 120_000
                DouyinVideoHttp.applyCdnHeaders(conn)
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "CDN HTTP $code for $displayName url=${videoUrl.take(96)}…")
                    conn.disconnect()
                    resolver.delete(uri, null, null)
                    return null
                }
                conn.inputStream.use { input -> input.copyTo(outStream) }
                conn.disconnect()
            } ?: run {
                resolver.delete(uri, null, null)
                return null
            }

            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            storedDownloadPath(resolver, uri)
        } catch (e: Exception) {
            Log.e(TAG, "download error: $displayName", e)
            try { resolver.delete(uri, null, null) } catch (_: Exception) { }
            null
        }
    }

    /** MediaStore 可自动重命名重名文件，必须查询插入 URI 的实际路径，不能按期望名称推算。 */
    private fun storedDownloadPath(resolver: ContentResolver, uri: Uri): String {
        val columns = arrayOf(MediaStore.Downloads.RELATIVE_PATH, MediaStore.Downloads.DISPLAY_NAME)
        val path = resolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val directory = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Downloads.RELATIVE_PATH))
            val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME))
            if (directory.isNullOrBlank() || name.isNullOrBlank()) return@use null
            "${directory.trimEnd('/')}/$name"
        }
        return path ?: throw IOException("无法读取已下载文件的实际存储路径")
    }
}
