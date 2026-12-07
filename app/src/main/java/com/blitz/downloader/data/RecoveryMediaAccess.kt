package com.blitz.downloader.data

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract as Docs
import androidx.core.content.ContextCompat
import com.blitz.downloader.model.RecoveryNames
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

internal open class RecoveryFileChanged(message: String, cause: Throwable? = null) : IOException(message, cause)
internal class MissingRecoveryMedia(path: String, cause: Throwable? = null) :
    RecoveryFileChanged("扫描后找不到文件「${path.substringAfterLast('/')}」，请检查文件位置并重新扫描", cause)

/** 同一逻辑路径对应本机文件或系统外部存储文档，不接受云盘、外部路径或任意 content URI。 */
class RecoveryMediaAccess internal constructor(
    private val context: Context,
    private val fixtureStorage: File? = null,
    private val documentTree: (() -> Uri?)? = null,
) {
    data class Entry(val name: String, val locator: String, val size: Long, val modified: Long, val directory: Boolean)
    private val resolver = context.contentResolver
    private val prefs = context.getSharedPreferences("media_recovery", Context.MODE_PRIVATE)
    val authorizationRevision: Long get() = prefs.getLong("tree_revision", 0)
    val rootId = "primary:" + RecoveryNames.root
    val tree: Uri? get() {
        documentTree?.let { return it() }
        return prefs.getString("tree", null)?.let(Uri::parse)?.takeIf { uri ->
            resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        }
    }
    fun grant(uri: Uri) {
        require(uri.authority == "com.android.externalstorage.documents" && Docs.isTreeUri(uri) &&
            Docs.getTreeDocumentId(uri) == rootId) { "请选择内部存储的 Download/bDouyin 文件夹" }
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        try { resolver.takePersistableUriPermission(uri, read or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        catch (_: SecurityException) { resolver.takePersistableUriPermission(uri, read) }
        check(prefs.edit().putString("tree", uri.toString()).putLong("tree_revision", authorizationRevision + 1).commit())
    }
    fun canUseFile(): Boolean = when {
        documentTree != null -> false
        fixtureStorage != null -> true
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT == 29 -> false
        tree != null -> false
        else -> ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    @Suppress("DEPRECATION")
    fun local(path: String): File {
        require(path == RecoveryNames.root || path.startsWith(RecoveryNames.root + "/"))
        require(path.split('/').all(RecoveryNames::safeName))
        val storage = (fixtureStorage ?: Environment.getExternalStorageDirectory()).canonicalFile
        val file = File(storage, path)
        if (file.canonicalFile != file) throw IOException("目录中存在链接，无法读取")
        return file
    }

    fun uri(path: String): Uri {
        val granted = tree ?: throw SecurityException("请重新授权 Download/bDouyin")
        require(path == RecoveryNames.root || path.startsWith(RecoveryNames.root + "/"))
        require(path.split('/').all(RecoveryNames::safeName))
        return Docs.buildDocumentUriUsingTree(granted, "primary:$path")
    }

    fun list(path: String): List<Entry> {
        if (canUseFile()) {
            val dir = local(path)
            val children = dir.listFiles() ?: throw IOException("无法读取目录「$path」，请确认目录存在并检查授权")
            return children.mapNotNull { child ->
                if (!RecoveryNames.safeName(child.name) || child.canonicalFile != child) null
                else Entry(child.name, child.absolutePath, child.length(), child.lastModified(), child.isDirectory)
            }
        }
        val parent = uri(path)
        val childrenUri = Docs.buildChildDocumentsUriUsingTree(parent, Docs.getDocumentId(parent))
        val columns = arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_DISPLAY_NAME,
            Docs.Document.COLUMN_MIME_TYPE, Docs.Document.COLUMN_SIZE, Docs.Document.COLUMN_LAST_MODIFIED)
        return resolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
            if (cursor.extras.getBoolean(Docs.EXTRA_LOADING) || cursor.extras.getString(Docs.EXTRA_ERROR) != null)
                throw IOException("系统仍在加载目录，稍后重试")
            buildList {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1) ?: continue
                    if (!RecoveryNames.safeName(name) || cursor.getString(0) != "primary:$path/$name")
                        throw IOException("系统文档路径与授权目录不一致")
                    add(Entry(name, uri("$path/$name").toString(), cursor.getLong(3), cursor.getLong(4),
                        cursor.getString(2) == Docs.Document.MIME_TYPE_DIR))
                }
            }
        } ?: throw IOException("系统未返回目录清单")
    }

    fun metadata(path: String): Pair<Long,Long> {
        if (canUseFile()) {
            val f = local(path)
            if (!f.isFile || !f.canRead()) throw readFailure(path)
            return f.length() to f.lastModified()
        }
        val fields = arrayOf(Docs.Document.COLUMN_DOCUMENT_ID,Docs.Document.COLUMN_SIZE,Docs.Document.COLUMN_LAST_MODIFIED)
        return resolver.query(uri(path),fields,null,null,null)?.use { c ->
            if (!c.moveToFirst()) throw readFailure(path)
            check(c.getString(0) == "primary:$path") { "所选文档与授权路径不一致" }
            c.getLong(1) to c.getLong(2)
        } ?: throw IOException("无法读取文档属性")
    }

    private fun readFailure(path: String, cause: Throwable? = null): IOException =
        if (definitelyMissing(path)) MissingRecoveryMedia(path, cause)
        else IOException("无法读取「$path」，请检查目录位置和读取权限", cause)

    fun open(path: String): ParcelFileDescriptor = try {
        if (canUseFile()) ParcelFileDescriptor.open(local(path), ParcelFileDescriptor.MODE_READ_ONLY)
        else resolver.openFileDescriptor(uri(path), "r") ?: throw FileNotFoundException(path)
    } catch (e: FileNotFoundException) {
        throw readFailure(path, e)
    }

    fun stream(path: String) = ParcelFileDescriptor.AutoCloseInputStream(open(path))

    /** 仅删除未匹配行指向的单个媒体文件。目录不能作为删除目标。 */
    internal fun deleteUnmatchedFile(path: String) {
        val folder = path.substringBeforeLast('/').removePrefix(RecoveryNames.root + "/")
        require(folder in setOf("videos", "images") &&
            RecoveryNames.parse(folder, path.substringAfterLast('/'))?.kind in setOf("VIDEO", "IMAGE"))
        deleteRecordedMediaFile(path)
    }

    internal fun deleteRecordedMediaFile(path: String) {
        val folder = path.substringBeforeLast('/').removePrefix(RecoveryNames.root + "/")
        require(folder in setOf("videos", "images", "covers") && RecoveryNames.safeName(path.substringAfterLast('/')))
        if (canUseFile()) {
            val file = local(path)
            check(file.isFile) { "文件已改变，请重新扫描" }
            check(file.delete()) { "无法删除文件，请检查目录写权限" }
            if (fixtureStorage == null) try {
                android.media.MediaScannerConnection.scanFile(context, arrayOf(file.path), null, null)
            } catch (e: RuntimeException) {
                android.util.Log.w("RecoveryMediaAccess", "媒体库刷新失败", e)
            }
        } else {
            val document = uri(path)
            val fields = arrayOf(Docs.Document.COLUMN_DOCUMENT_ID, Docs.Document.COLUMN_MIME_TYPE, Docs.Document.COLUMN_FLAGS)
            val deletable = resolver.query(document, fields, null, null, null)?.use { cursor ->
                cursor.moveToFirst() && cursor.getString(0) == "primary:$path" &&
                    cursor.getString(1)?.let { it != Docs.Document.MIME_TYPE_DIR } == true &&
                    cursor.getInt(2) and Docs.Document.FLAG_SUPPORTS_DELETE != 0
            }
            check(deletable == true) { "该文件不可删除，请重新授权 bDouyin 目录的读写权限" }
            check(Docs.deleteDocument(resolver, document)) { "系统未能删除此文件，请检查目录写权限" }
            check(definitelyMissing(path)) { "无法核实系统已删除文件，请检查目录后重试" }
        }
    }

    internal fun readableCover(path: String): Boolean = try {
        imageSize(path) != null
    } catch (_: java.io.IOException) {
        false
    }

    fun imageSize(path: String): com.blitz.downloader.util.MediaOrientationProbe.Size? {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        stream(path).use { android.graphics.BitmapFactory.decodeStream(it,null,options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        val rotate = stream(path).use { androidx.exifinterface.media.ExifInterface(it).rotationDegrees }
        return if (rotate == 90 || rotate == 270) com.blitz.downloader.util.MediaOrientationProbe.Size(options.outHeight,options.outWidth)
        else com.blitz.downloader.util.MediaOrientationProbe.Size(options.outWidth,options.outHeight)
    }

    internal data class VideoMetadata(val size: com.blitz.downloader.util.MediaOrientationProbe.Size, val durationMs: Long)

    fun videoSize(path: String) = videoMetadata(path)?.size

    internal fun videoMetadata(path: String): VideoMetadata? {
        val reader = android.media.MediaMetadataRetriever()
        return try {
            open(path).use { fd ->
                reader.setDataSource(fd.fileDescriptor)
                val w = reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
                val h = reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
                val rotation = reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                val size = if (rotation == "90" || rotation == "270") com.blitz.downloader.util.MediaOrientationProbe.Size(h,w)
                    else com.blitz.downloader.util.MediaOrientationProbe.Size(w,h)
                val duration = reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                VideoMetadata(size, duration)
            }
        } catch (e: RuntimeException) {
            if (e is SecurityException || e is kotlinx.coroutines.CancellationException) throw e
            null
        } finally { reader.release() }
    }

    /** 缺失必须由成功读取的父目录清单证明；目录本身不可读时保留记录。 */
    fun definitelyMissing(path: String): Boolean = try {
        val folder = path.substringBeforeLast('/')
        folder.removePrefix(RecoveryNames.root + "/") in RecoveryNames.folders &&
            list(folder).none { it.name == path.substringAfterLast('/') } &&
            (!canUseFile() || !android.system.OsConstants.S_ISLNK(android.system.Os.lstat(local(folder).path + "/" + path.substringAfterLast('/')).st_mode))
    } catch (e: android.system.ErrnoException) {
        e.errno == android.system.OsConstants.ENOENT
    } catch (_: Exception) { false }
}
