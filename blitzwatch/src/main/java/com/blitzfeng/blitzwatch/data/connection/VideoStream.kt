package com.blitzfeng.blitzwatch.data.connection

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

// 只有这个短期对象知道签名地址。播放器、异常链及媒体标识均不接触真实 URL。
internal class VideoLink(client: OkHttpClient, private val url: HttpUrl, override val size: Long) : StreamTarget {
    private val media = client.newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    fun request(first: Long, last: Long): Call = media.newCall(
        Request.Builder().url(url).header("Accept-Encoding", "identity")
            .header("Range", "bytes=$first-$last").build()
    )
}

internal class StreamFailure(val problem: Problem) : IOException(problem.name)

// 每次准备独占一个取消域。先关闭入口，再中断已登记的调用，覆盖连接、等待响应头和阻塞读。
internal class StreamCalls(private val link: VideoLink) {
    private val calls = mutableSetOf<Call>()
    private var cancelled = false

    @Synchronized fun begin(first: Long, last: Long): Call {
        if (cancelled) throw StreamFailure(Problem.NETWORK)
        return link.request(first, last).also { calls += it }
    }

    @Synchronized fun finished(call: Call) { calls.remove(call) }

    fun cancel() {
        val active = synchronized(this) {
            cancelled = true
            calls.toList()
        }
        active.forEach(Call::cancel)
    }

    fun stream(onBytes: (Int, Boolean) -> Unit = { _, _ -> }) = VideoStream(this, link.size, onBytes)
}

internal class VideoStream(
    private val calls: StreamCalls, private val size: Long, private val onBytes: (Int, Boolean) -> Unit,
) : MediaStream {
    private var call: Call? = null
    private var response: Response? = null
    private var remaining = 0L

    override fun open(start: Long, length: Long): Long = protectedRead {
        if (start !in 0..size || length < -1 || call != null) throw StreamFailure(Problem.DAMAGED)
        remaining = if (length == -1L) size - start else minOf(length, size - start)
        if (remaining == 0L) return@protectedRead 0L
        val last = start + remaining - 1
        val pending = calls.begin(start, last)
        call = pending
        val result = pending.execute()
        response = result
        val ranges = result.headers("Content-Range")
        val expected = when (result.code) {
            206 -> {
                if (ranges.singleOrNull() != "bytes $start-$last/$size") throw StreamFailure(Problem.DAMAGED)
                remaining
            }
            200 -> {
                if (ranges.isNotEmpty()) throw StreamFailure(Problem.DAMAGED)
                size
            }
            401, 403, 410 -> throw StreamFailure(Problem.SIGN_EXPIRED)
            in 300..399 -> throw StreamFailure(Problem.REDIRECT)
            404 -> throw StreamFailure(Problem.MISSING)
            408, 429, in 500..599 -> throw StreamFailure(Problem.NETWORK)
            else -> throw StreamFailure(Problem.RESPONSE)
        }
        val body = result.body ?: throw StreamFailure(Problem.DAMAGED)
        if (result.headers("Content-Encoding").any { !it.equals("identity", true) } ||
            result.headers("Content-Length").size > 1 ||
            body.contentLength() != expected && !(result.code == 206 && body.contentLength() == -1L)
        ) throw StreamFailure(Problem.DAMAGED)
        // 忽略 Range 的站点只接受长度正确的原文件，从头流式丢弃前缀。
        if (result.code == 200 && start > 0) {
            var left = start
            val scratch = ByteArray(8192)
            while (left > 0) {
                val read = body.source().read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
                if (read < 0) throw StreamFailure(Problem.NETWORK)
                onBytes(read, true)
                left -= read
            }
        }
        remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = protectedRead {
        if (length == 0) return@protectedRead 0
        if (remaining == 0L) return@protectedRead -1
        val body = response?.body ?: throw StreamFailure(Problem.NETWORK)
        val count = body.source().read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count < 0) throw StreamFailure(Problem.NETWORK)
        onBytes(count, false)
        remaining -= count
        if (remaining == 0L && body.contentLength() < 0 && !body.source().exhausted()) {
            throw StreamFailure(Problem.DAMAGED)
        }
        count
    }

    private inline fun <T> protectedRead(block: () -> T): T = try {
        block()
    } catch (error: Exception) {
        close()
        throw when (error) {
            is StreamFailure -> error
            is SSLException -> StreamFailure(Problem.CERTIFICATE)
            else -> StreamFailure(Problem.NETWORK)
        }
    }

    override fun close() {
        call?.let {
            if (remaining > 0) it.cancel()
            calls.finished(it)
        }
        runCatching { response?.close() }
        response = null
        call = null
        remaining = 0
    }
}
