package com.blitzfeng.blitzwatch.data.connection

import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*

internal sealed interface StreamTarget { val size: Long }
internal interface MediaStream : AutoCloseable {
    fun open(start: Long, length: Long): Long
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
}

// 持有取流操作，不保存签名或通道。每个缺口只申请一次租约，两路使用同一连接池。
internal class HomeLink(
    override val size: Long,
    val pump: suspend (Long, Long, suspend (ByteArray) -> Unit) -> Unit,
) : StreamTarget

internal const val BLOCK_SIZE = 2 * 1024 * 1024

// 消费端最多持有一块，生产端最多两块（含在途），合计不超过 6 MiB。
// 文件头和跳读优先，第二次读才会消费持续预取的正文。
internal suspend fun prefetchHome(
    start: Long, end: Long, deliver: suspend (ByteArray) -> Unit,
    read: suspend (Long, Int) -> ByteArray,
) = coroutineScope {
    require(start >= 0 && end > start)
    var cursor = start
    fun next(limit: Int): Deferred<ByteArray> {
        val offset = cursor
        val length = minOf(limit.toLong(), end - cursor).toInt()
        cursor += length
        return async {
            read(offset, length).also { if (it.size != length) fail(Problem.DAMAGED) }
        }
    }
    deliver(next(if (start == 0L) 256 * 1024 else 512 * 1024).await())
    val pending = ArrayDeque<Deferred<ByteArray>>()
    while (cursor < end || pending.isNotEmpty()) {
        while (pending.size < 2 && cursor < end) pending.addLast(next(BLOCK_SIZE))
        deliver(pending.removeFirst().await())
    }
}

// Media3 以阻塞接口消费。关闭或加载线程被中断会同时取消等待和两路请求。
internal class HomeStream(
    private val target: HomeLink, private val owner: Job, private val onBytes: (Int) -> Unit,
) : MediaStream {
    private val chunks = Channel<ByteArray>(Channel.RENDEZVOUS)
    private val continued = CompletableDeferred<Unit>()
    private var producer: Job? = null
    private var buffer = ByteArray(0)
    private var offset = 0

    override fun open(start: Long, length: Long): Long {
        if (start !in 0..target.size || length < -1 || producer != null) throw StreamFailure(Problem.DAMAGED)
        val count = if (length == -1L) target.size - start else minOf(length, target.size - start)
        producer = CoroutineScope(owner + Dispatchers.IO).launch {
            try {
                var first = true
                if (count > 0) target.pump(start, start + count) {
                    onBytes(it.size)
                    chunks.send(it)
                    // 容器可能只探测文件头就跳到尾部，确认读完首段后再并发取正文。
                    if (first && count > it.size) continued.await()
                    first = false
                }
                chunks.close()
            } catch (e: Exception) {
                chunks.close(StreamFailure((e as? ConnectionFailure)?.problem ?: Problem.NETWORK))
            }
        }.also { it.invokeOnCompletion { chunks.close(StreamFailure(Problem.NETWORK)) } }
        return count
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (this.offset == this.buffer.size) {
            try {
                if (this.buffer.isNotEmpty()) continued.complete(Unit)
                val result = runBlocking { chunks.receiveCatching() }
                result.exceptionOrNull()?.let { throw it }
                this.buffer = result.getOrNull() ?: return -1
                this.offset = 0
            } catch (e: Exception) {
                close()
                throw e as? StreamFailure ?: StreamFailure(Problem.NETWORK)
            }
        }
        val count = minOf(length, this.buffer.size - this.offset)
        this.buffer.copyInto(buffer, offset, this.offset, this.offset + count)
        this.offset += count
        return count
    }

    override fun close() {
        producer?.cancel()
        chunks.cancel()
    }
}

/** 严格校验每个响应的原始范围和字节数。若服务提供版本标识，换签或跳读也不能混用。 */
internal class HomeRanges(private val size: Long) {
    private val validator = AtomicReference<String?>()

    suspend fun read(client: OkHttpClient, url: HttpUrl, start: Long, length: Int): ByteArray =
        suspendCancellableCoroutine { continuation ->
            require(length in 1..BLOCK_SIZE && start >= 0 && start <= size - length)
            val last = start + length - 1
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
                .header("Range", "bytes=$start-$last").build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(ConnectionFailure(Problem.NETWORK)))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use {
                            when (it.code) {
                                206 -> Unit
                                401, 403, 410 -> fail(Problem.SIGN_EXPIRED)
                                404 -> fail(Problem.MISSING)
                                in 300..399 -> fail(Problem.REDIRECT)
                                408, 429, in 500..599 -> fail(Problem.NETWORK)
                                else -> fail(Problem.DAMAGED)
                            }
                            val body = it.body ?: fail(Problem.DAMAGED)
                            if (it.headers("Content-Range").singleOrNull() != "bytes $start-$last/$size" ||
                                it.headers("Content-Encoding").any { encoding -> !encoding.equals("identity", true) } ||
                                it.headers("Content-Length").size > 1 || it.headers("ETag").size > 1 ||
                                it.headers("Last-Modified").size > 1 ||
                                body.contentLength() != -1L && body.contentLength() != length.toLong()
                            ) fail(Problem.DAMAGED)
                            val version = it.header("ETag") ?: it.header("Last-Modified").orEmpty()
                            validator.compareAndSet(null, version)
                            if (validator.get() != version) fail(Problem.DAMAGED)
                            val bytes = ByteArray(length)
                            body.source().readFully(bytes)
                            if (!body.source().exhausted()) fail(Problem.DAMAGED)
                            Result.success(bytes)
                        }
                    } catch (e: Exception) {
                        Result.failure(e as? ConnectionFailure ?: ConnectionFailure(Problem.DAMAGED))
                    }
                    continuation.resumeWith(result)
                }
            })
        }
}
