package com.blitzfeng.blitztransfer.net

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

private const val CHUNK = 128 * 1024
private const val PING = 1
private const val FILE = 2
private const val OK = 3

data class Header(val name: String, val size: Long) {
    init {
        require(name.isNotBlank() && name.length <= 512 && size >= -1)
    }
}

/** 在已认证的单条 TLS 连接上顺序收发。-1 表示来源无法提前提供长度。 */
class FileChannel(input: InputStream, output: OutputStream) {
    private val reader = DataInputStream(input.buffered(CHUNK))
    private val writer = DataOutputStream(output.buffered(CHUNK))
    private val bytes = ByteArray(CHUNK)

    fun ping() {
        writer.writeByte(PING)
        writer.flush()
        check(reader.readUnsignedByte() == OK)
    }

    fun send(header: Header, source: InputStream, progress: (Long) -> Unit) {
        writer.writeByte(FILE)
        writer.writeUTF(header.name)
        writer.writeLong(header.size)
        var count = 0L
        while (true) {
            val length = source.read(bytes)
            if (length == -1) break
            check(length > 0)
            count += length
            check(header.size == -1L || count <= header.size)
            writer.writeInt(length)
            writer.write(bytes, 0, length)
            progress(count)
        }
        check(header.size == -1L || count == header.size)
        writer.writeInt(0)
        writer.writeLong(count)
        writer.flush()
        check(reader.readUnsignedByte() == OK && reader.readLong() == count)
    }

    /** 保存回调需要同步消费数据并提交成功，返回后才回执。 */
    fun receive(save: (Header, (OutputStream, (Long) -> Unit) -> Unit) -> Unit) {
        when (reader.readUnsignedByte()) {
            PING -> writer.writeByte(OK)
            FILE -> {
                val header = Header(reader.readUTF(), reader.readLong())
                var count = 0L
                var complete = false
                save(header) { sink, progress ->
                    check(!complete)
                    while (true) {
                        val length = reader.readInt()
                        if (length == 0) break
                        require(length in 1..CHUNK)
                        count += length
                        require(header.size == -1L || count <= header.size)
                        reader.readFully(bytes, 0, length)
                        sink.write(bytes, 0, length)
                        progress(count)
                    }
                    require(reader.readLong() == count && (header.size == -1L || count == header.size))
                    complete = true
                }
                check(complete)
                writer.writeByte(OK)
                writer.writeLong(count)
            }
            else -> error("无效的传输指令")
        }
        writer.flush()
    }
}
