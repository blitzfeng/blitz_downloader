package com.blitz.downloader.cloud

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import java.io.InputStream

internal const val UPLOAD_WORKERS = 3

internal data class PublishProgress(
    val state: String, val files: Int, val bytes: Long, val uploaded: Int,
    val sent: Long, val bytesPerSecond: Long, val secondsLeft: Long?, val inFlight: Long
)

// 当前轮的网络字节与已核验的原文件字节分别统计，重试和密文开销不计入已完成量。
internal class TransferMeter(private val total: Long, private var files: Int, private var bytes: Long,
                             private val report: (PublishProgress) -> Unit) {
    private var uploaded = 0
    private var sent = 0L
    private var started = 0L
    private var last = 0L
    private var state = "准备传输"
    private var uploadLabel = "上传与校验中"
    private var lastSent = 0L
    private var speed = 0L
    private var inFlight = 0L

    @Synchronized fun phase(label: String) {
        uploadLabel = label
        emit(label)
    }

    @Synchronized fun emit(label: String = state, force: Boolean = false) {
        val now = System.nanoTime()
        val samePhase = label.substringBefore(' ') == state.substringBefore(' ')
        state = label
        if (!force && samePhase && now-last < 500_000_000L) return
        last = now
        if (started != 0L && now-started >= 1_000_000_000L) {
            speed = ((sent-lastSent) * 1e9 / (now-started)).toLong()
            started = now
            lastSent = sent
        }
        val remaining = total - bytes - inFlight
        val left = if (speed > 0 && remaining > 0 && label.startsWith("上传"))
            (remaining+speed-1)/speed else null
        report(PublishProgress(label,files,bytes,uploaded,sent,speed,left,inFlight))
    }

    @Synchronized fun sent(delta: Long) {
        if (started == 0L) started = System.nanoTime()
        sent += delta
        inFlight += delta
        if (System.nanoTime()-last >= 500_000_000L) emit(uploadLabel)
    }

    @Synchronized fun uploaded() {
        uploaded++
        emit(uploadLabel)
    }

    @Synchronized fun finish(size: Long) {
        bytes += size
        files++
        emit(force = true)
    }

    @Synchronized fun verified(size: Long) {
        inFlight -= size
    }
}

internal data class Receipt(val ref: Ref, val reused: Checkpoint? = null)

// 三个上传者共享有界队列。只有唯一的校验消费者可登记成功和写入最终映射。
internal class TransferQueue(private val dav: WebDav, private val base: String, val meter: TransferMeter) {
    suspend fun upload(ref: Ref, open: () -> InputStream, checkedMissing: Boolean, worker: Int): Receipt {
        val context = currentCoroutineContext()
        context.ensureActive()
        var previous = 0L
        dav.upload(base + ref.path,ref.digest,open,checkedMissing,worker = worker) { n ->
            context.ensureActive()
            meter.sent(n-previous)
            previous = n
        }
        meter.uploaded()
        return Receipt(ref)
    }

    suspend fun <T> process(count: Int, produce: suspend SendChannel<T>.() -> Unit,
                            send: suspend (T,Int) -> Receipt, finish: (T,Checkpoint) -> Unit) {
        if (count == 0) return
        withContext(Dispatchers.IO) {
            // 只预留三个待发送项。发送完本批的描述后即可查询下一批，不等待慢文件或回执。
            val ready = Channel<T>(UPLOAD_WORKERS)
            val pending = Channel<Pair<T,Receipt>>(6)
            val producer = async {
                ready.produce()
                ready.close()
            }
            val writers = async {
                List(minOf(UPLOAD_WORKERS,count)) { worker ->
                    async {
                        for (item in ready) {
                            ensureActive()
                            dav.guard()
                            pending.send(item to send(item,worker))
                        }
                    }
                }.awaitAll()
                pending.close()
            }
            val reader = async {
                for (first in pending) {
                    val group = mutableListOf(first)
                    // 短暂合并同时完成的请求，不等待整个批次中最慢的大文件。
                    if (first.second.reused == null && count > 1) delay(45)
                    while (group.size < 12) group.add(pending.tryReceive().getOrNull() ?: break)
                    val fresh = group.map { it.second }.filter { it.reused == null }
                    val hashes = if (fresh.isEmpty()) null else dav.hashes(fresh.map { base + it.ref.path })
                    var n = 0
                    for ((item,receipt) in group) {
                        ensureActive()
                        dav.guard()
                        val ref = receipt.ref
                        val checked = receipt.reused ?: if (hashes == null) {
                            meter.emit("上传与回读校验中")
                            Checkpoint(ref,dav.readObject(base + ref.path,ref.digest).strongTag)
                        } else {
                            ensure(hashes[n++] == ref.digest,"服务器校验失败，请检查网盘文件")
                            Checkpoint(ref,null)
                        }
                        if (receipt.reused == null) meter.verified(ref.size)
                        finish(item,checked)
                    }
                }
            }
            awaitAll(producer,writers,reader)
        }
    }
}
