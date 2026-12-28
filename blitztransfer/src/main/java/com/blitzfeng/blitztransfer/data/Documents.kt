package com.blitzfeng.blitztransfer.data

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.IntentCompat
import com.blitzfeng.blitztransfer.net.Header

data class DocumentItem(val uri: Uri, val name: String, val size: Long = -1, val folder: Boolean = false) {
    val header get() = Header(name, size)
}

fun sharedFiles(intent: Intent): List<Uri> {
    val streams = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(
            intent, Intent.EXTRA_STREAM, Uri::class.java
        ).orEmpty().filterIsInstance<Uri>()
        else -> return emptyList()
    }
    val clip = intent.clipData
    return (streams + if (clip == null) emptyList() else
        (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri })
        .filter { it.scheme == ContentResolver.SCHEME_CONTENT && !it.authority.isNullOrBlank() }
        .distinct()
}

private fun displayName(raw: String?, mime: String?): String {
    val name = safeName(raw.orEmpty())
    val suffix = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
    return if ('.' !in name && !suffix.isNullOrBlank()) "$name.$suffix" else name
}

fun ContentResolver.describe(uri: Uri): DocumentItem {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    val mime = runCatching { getType(uri) }.getOrNull()
    val row = query(uri, columns, null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val name = cursor.getColumnIndex(columns[0]).takeIf { it >= 0 }?.let(cursor::getString)
        val size = cursor.getColumnIndex(columns[1]).takeIf { it >= 0 && !cursor.isNull(it) }
            ?.let(cursor::getLong) ?: -1L
        DocumentItem(uri, displayName(name, mime), size.coerceAtLeast(-1))
    }
    return row ?: DocumentItem(uri, displayName(uri.lastPathSegment, mime))
}

fun ContentResolver.children(folder: Uri): List<DocumentItem> {
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getDocumentId(folder))
    val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_SIZE, Document.COLUMN_MIME_TYPE)
    val result = mutableListOf<DocumentItem>()
    checkNotNull(query(children, projection, null, null, null)).use { cursor ->
        while (cursor.moveToNext()) {
            val uri = DocumentsContract.buildDocumentUriUsingTree(folder, cursor.getString(0))
            val mime = cursor.getString(3)
            val size = if (cursor.isNull(2)) -1L else cursor.getLong(2).coerceAtLeast(-1)
            result += DocumentItem(uri, displayName(cursor.getString(1), mime), size, mime == Document.MIME_TYPE_DIR)
        }
    }
    return result.sortedWith(compareByDescending<DocumentItem> { it.folder }.thenBy { it.name.lowercase() })
}
