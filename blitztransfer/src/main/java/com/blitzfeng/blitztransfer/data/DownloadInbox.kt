package com.blitzfeng.blitztransfer.data

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import com.blitzfeng.blitztransfer.net.Header
import java.io.File
import java.io.OutputStream

const val DOWNLOAD_PATH = "Download/闪传/"

data class ReceivedFile(
    val uri: Uri,
    val name: String,
    val size: Long,
    val modified: Long,
    val privateCopy: Boolean = false,
)

fun fileMime(name: String): String {
    val extension = name.substringAfterLast('.', "").lowercase()
    return if (extension == "apk") "application/vnd.android.package-archive"
        else MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
}

fun Context.canSaveDownloads() = Build.VERSION.SDK_INT >= 29 ||
    checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

class DownloadInbox(private val context: Context) {
    private val resolver = context.contentResolver
    private val oldInbox = File(context.filesDir, "inbox")

    @Suppress("DEPRECATION")
    private val legacy by lazy {
        Inbox(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "闪传"))
    }

    private fun File.entry(privateCopy: Boolean = false) = ReceivedFile(
        FileProvider.getUriForFile(context, "${context.packageName}.inbox", this),
        name, length(), lastModified(), privateCopy
    )

    fun cleanup() {
        File(context.filesDir, "incoming").listFiles()?.filter { it.extension == "part" }?.forEach { it.delete() }
        if (Build.VERSION.SDK_INT < 29 && context.canSaveDownloads()) legacy.cleanup()
    }

    fun files(): List<ReceivedFile> {
        val old = oldInbox.listFiles().orEmpty().filter { it.isFile }.map { it.entry(privateCopy = true) }
        val public = when {
            Build.VERSION.SDK_INT >= 29 -> downloads()
            context.canSaveDownloads() -> legacy.files().map { it.entry() }
            else -> emptyList()
        }
        return (public + old).sortedByDescending { it.modified }
    }

    fun save(header: Header, write: (OutputStream) -> Unit): ReceivedFile {
        if (Build.VERSION.SDK_INT >= 29) return saveDownload(header, write)
        val file = legacy.save(header, write)
        MediaScannerConnection.scanFile(context, arrayOf(file.path), arrayOf(fileMime(file.name)), null)
        return file.entry()
    }

    @get:RequiresApi(29)
    private val collection get() = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    @RequiresApi(29)
    private fun downloads(): List<ReceivedFile> {
        val columns = arrayOf(MediaColumns._ID, MediaColumns.DISPLAY_NAME, MediaColumns.SIZE, MediaColumns.DATE_MODIFIED)
        val selection = "${MediaColumns.RELATIVE_PATH} = ? AND ${MediaColumns.IS_PENDING} = 0 AND " +
            "${MediaColumns.OWNER_PACKAGE_NAME} = ?"
        val result = mutableListOf<ReceivedFile>()
        resolver.query(collection, columns, selection, arrayOf(DOWNLOAD_PATH, context.packageName), null)?.use { rows ->
            while (rows.moveToNext()) {
                result += ReceivedFile(ContentUris.withAppendedId(collection, rows.getLong(0)),
                    rows.getString(1), rows.getLong(2), rows.getLong(3) * 1000)
            }
        }
        return result
    }

    @RequiresApi(29)
    @Suppress("DEPRECATION")
    private fun saveDownload(header: Header, write: (OutputStream) -> Unit): ReceivedFile {
        val name = safeName(header.name)
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, name)
            put(MediaColumns.MIME_TYPE, fileMime(name))
            put(MediaColumns.RELATIVE_PATH, DOWNLOAD_PATH)
            put(MediaColumns.IS_PENDING, 1)
        }
        // 插入新行，由系统分配不冲突的文件名。写入和关闭流都成功后才发布。
        val uri = checkNotNull(resolver.insert(collection, values))
        var published = false
        try {
            val available = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
            checkNotNull(resolver.openOutputStream(uri, "w")).use { writeChecked(header, available, it, write) }
            val complete = ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }
            check(resolver.update(uri, complete, null, null) == 1)
            published = true
            val item = runCatching { resolver.describe(uri) }.getOrNull()
            return ReceivedFile(uri, item?.name ?: name, item?.size ?: header.size, System.currentTimeMillis())
        } finally {
            if (!published) runCatching { resolver.delete(uri, null, null) }
        }
    }
}
