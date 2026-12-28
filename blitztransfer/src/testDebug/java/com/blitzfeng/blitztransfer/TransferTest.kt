package com.blitzfeng.blitztransfer

import com.blitzfeng.blitztransfer.data.Inbox
import com.blitzfeng.blitztransfer.data.safeName
import com.blitzfeng.blitztransfer.net.FileChannel
import com.blitzfeng.blitztransfer.net.Header
import com.blitzfeng.core.pairing.TransferInvitation
import com.blitzfeng.core.pairing.TransferLoopback
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class TransferTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 20000) fun encryptedBatchAndReceipts() {
        val inbox = Inbox(File(temp.root, "inbox"))
        val sample = ByteArray(4 * 1024 * 1024 + 7) { it.toByte() }
        val qr = CompletableFuture<TransferInvitation>()
        TransferLoopback.link().use { receiver ->
            val receive = CompletableFuture.runAsync {
                val socket = receiver.listen { qr.complete(it) }
                val channel = FileChannel(socket.inputStream, socket.outputStream)
                repeat(4) {
                    channel.receive { header, copy -> inbox.save(header) { copy(it) {} } }
                }
            }
            TransferLoopback.link().use { sender ->
                val socket = sender.connect(TransferLoopback.scan(qr.get(5, TimeUnit.SECONDS)))
                val channel = FileChannel(socket.inputStream, socket.outputStream)
                channel.ping()
                channel.send(Header("测试.APK", sample.size.toLong()), sample.inputStream()) {}
                assertArrayEquals(sample, inbox.files().single().readBytes())
                channel.send(Header("测试.APK", -1), byteArrayOf(7, 8).inputStream()) {}
                channel.send(Header("空文件", 0), byteArrayOf().inputStream()) {}
                receive.get(4, TimeUnit.SECONDS)
                assertArrayEquals(byteArrayOf(7, 8), inbox.files().first { it.name == "测试 (1).APK" }.readBytes())
                assertEquals(0L, inbox.files().first { it.name == "空文件" }.length())
            }
        }
    }

    @Test fun incompleteOrInvalidFramesNeverPublishOrAcknowledge() {
        val inbox = Inbox(File(temp.root, "inbox"))
        listOf(-2, 0, 1, 4, Int.MAX_VALUE).forEach { length ->
            val encoded = ByteArrayOutputStream()
            DataOutputStream(encoded).apply {
                writeByte(2)
                writeUTF("测试.png")
                writeLong(3)
                writeInt(length)
                writeByte(42)
            }
            val response = ByteArrayOutputStream()
            assertThrows(Exception::class.java) {
                FileChannel(encoded.toByteArray().inputStream(), response).receive { header, copy ->
                    inbox.save(header) { copy(it) {} }
                }
            }
            assertTrue(inbox.files().isEmpty())
            assertTrue(File(temp.root, "inbox/.incoming").listFiles().orEmpty().isEmpty())
            assertEquals(0, response.size())
        }
    }

    @Test fun missingReceiptAndIncorrectSourceLengthFail() {
        for (size in listOf(-1L, 0L, 2L)) {
            val channel = FileChannel(byteArrayOf().inputStream(), ByteArrayOutputStream())
            assertThrows(Exception::class.java) {
                channel.send(Header("源", size), byteArrayOf(1).inputStream()) {}
            }
        }
    }

    @Test fun pathsAndDisguisedNamesStayInInbox() {
        val inbox = Inbox(File(temp.root, "inbox"))
        for (name in listOf("../../root.apk", "a\\b\u202e.png", ".", "文".repeat(300) + ".png")) {
            val saved = inbox.save(Header(name, 1)) { it.write(0) }
            assertEquals(File(temp.root, "inbox").canonicalFile, saved.canonicalFile.parentFile)
            assertFalse(saved.name.contains('\u202e'))
            assertTrue(saved.name.toByteArray().size < 255)
        }
        assertTrue(safeName("文".repeat(300) + ".png").endsWith(".png"))
    }
}
