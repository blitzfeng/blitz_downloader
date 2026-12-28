package com.blitzfeng.blitztransfer

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import com.blitzfeng.blitztransfer.data.ReceivedFile
import android.widget.Toast
import com.blitzfeng.blitztransfer.data.fileMime

internal fun Activity.viewIntent(file: ReceivedFile): Intent {
    val uri = file.uri
    val mime = fileMime(file.name)
    return Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

fun Activity.openFile(file: ReceivedFile) {
    try {
        startActivity(viewIntent(file))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, "系统没有可以打开该文件的应用", Toast.LENGTH_LONG).show()
    } catch (_: SecurityException) {
        Toast.makeText(this, "系统限制了此操作，请检查应用权限", Toast.LENGTH_LONG).show()
    }
}
