package com.blitzfeng.blitztransfer

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import android.provider.MediaStore
import android.os.Build
import com.blitzfeng.blitztransfer.data.DownloadInbox
import com.blitzfeng.blitztransfer.data.ReceivedFile
import com.blitzfeng.blitztransfer.data.DOWNLOAD_PATH
import com.blitzfeng.blitztransfer.data.sharedFiles
import com.blitzfeng.blitztransfer.net.FileChannel
import com.blitzfeng.blitztransfer.net.Header
import com.blitzfeng.core.pairing.TransferInvitation
import com.blitzfeng.core.pairing.TransferLoopback
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class AndroidTransferTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun switchRoles() {
        compose.onNodeWithText("扫码连接").assertIsDisplayed()
        compose.onNodeWithText("接收").performClick()
        compose.onNodeWithText("生成接收码").assertIsDisplayed()
        compose.onNodeWithText("发送").performClick()
        compose.onNodeWithText("浏览目录").assertIsDisplayed()
    }

    @Test fun publicFolderDuplicatesAndInterruption() {
        if (Build.VERSION.SDK_INT < 29) return
        val activity = compose.activity
        val inbox = DownloadInbox(activity)
        val resolver = activity.contentResolver
        val key = UUID.randomUUID().toString()
        val files = mutableListOf<ReceivedFile>()
        try {
            repeat(2) { index ->
                files += inbox.save(Header("$key.txt", 1)) { it.write(index) }
            }
            assertNotEquals(files.first().name, files.last().name)
            files.forEachIndexed { index, file ->
                val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING)
                resolver.query(file.uri, columns, null, null, null)!!.use {
                    assertTrue(it.moveToFirst())
                    assertEquals(DOWNLOAD_PATH, it.getString(0))
                    assertEquals(0, it.getInt(1))
                }
                assertEquals(index, resolver.openInputStream(file.uri)!!.use { it.read() })
            }
            try {
                inbox.save(Header("$key-failed.txt", 2)) {
                    it.write(1)
                    throw IOException("模拟连接中断")
                }
                fail("应该中止")
            } catch (_: IOException) {
                assertFalse(inbox.files().any { it.name.startsWith("$key-failed") })
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            @Suppress("DEPRECATION")
            resolver.query(MediaStore.setIncludePending(collection), arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("$key-failed%"), null)!!.use { assertEquals(0, it.count) }
        } finally {
            files.forEach { resolver.delete(it.uri, null, null) }
        }
    }

    @Test fun encryptedTransferAndSharedContent() {
        val activity = compose.activity
        val inbox = DownloadInbox(activity)
        val qr = CompletableFuture<TransferInvitation>()
        val files = mutableListOf<ReceivedFile>()
        try {
            TransferLoopback.link().use { receiver ->
                val receive = CompletableFuture.runAsync {
                    val socket = receiver.listen { qr.complete(it) }
                    val channel = FileChannel(socket.inputStream, socket.outputStream)
                    repeat(2) {
                        channel.receive { header, copy -> files += inbox.save(header) { copy(it) {} } }
                    }
                }
                TransferLoopback.link().use { sender ->
                    val socket = sender.connect(TransferLoopback.scan(qr.get(15, TimeUnit.SECONDS)))
                    val channel = FileChannel(socket.inputStream, socket.outputStream)
                    for (name in listOf("样例.APK", "样例.png")) {
                        channel.send(Header(name, 3), byteArrayOf(1, 2, 3).inputStream()) {}
                    }
                    receive.get(10, TimeUnit.SECONDS)
                }
            }
            val reopened = DownloadInbox(activity).files()
            assertTrue(files.all { saved -> reopened.any { it.uri == saved.uri && it.size == 3L } })
            val intents = files.map { activity.viewIntent(it) }
            assertEquals(listOf("application/vnd.android.package-archive", "image/png"), intents.map { it.type })
            val uris = intents.map { intent ->
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
                val uri = requireNotNull(intent.data)
                assertEquals("content", uri.scheme)
                assertArrayEquals(byteArrayOf(1, 2, 3), activity.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
                uri
            }
            val single = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.first())
            assertEquals(uris.take(1), sharedFiles(single))
            val multiple = Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            multiple.clipData = ClipData.newRawUri("重复", uris.first()).apply {
                addItem(ClipData.Item(Uri.parse("file:///ignored")))
            }
            assertEquals(uris, sharedFiles(multiple))
            compose.runOnUiThread {
                activity.startActivity(multiple.setClass(activity, MainActivity::class.java).setType("*/*"))
            }
            compose.waitUntil(10000) {
                compose.onAllNodes(androidx.compose.ui.test.hasText("待发送 · 2")).fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            files.forEach { activity.contentResolver.delete(it.uri, null, null) }
        }
    }
}
