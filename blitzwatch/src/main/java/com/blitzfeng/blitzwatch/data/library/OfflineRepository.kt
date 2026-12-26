package com.blitzfeng.blitzwatch.data.library

import androidx.room.withTransaction
import com.blitzfeng.blitzwatch.data.connection.*
import com.blitzfeng.blitzwatch.data.library.DownloadStatus.*
import com.blitzfeng.blitzwatch.playback.*
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 每个授权快照只有一个调度循环。文件传输在事务外运行，发布和回收共用短临界区。 */
internal class OfflineRepository(
    owner: CoroutineScope,
    private val database: () -> WatchDatabase,
    private val library: StateFlow<LibraryState>,
    private val cache: PlaybackCache,
    root: File,
    private val online: () -> Boolean,
    private val resolve: suspend (HomeRevision, Asset) -> VideoLink,
    private val ready: suspend () -> Unit = {},
) : LocalCopies {
    private val scope = CoroutineScope(owner.coroutineContext + Dispatchers.IO)
    private val disk = OfflineFiles(root)
    private val current = MutableStateFlow(OfflineState())
    val state = current.asStateFlow()
    private val lock = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private fun signal() { wake.trySend(Unit) }
    private val db get() = database()
    private val dao get() = db.offline()

    private class Worker {
        lateinit var job: Job
        @Volatile var calls: StreamCalls? = null
        fun stop() {
            job.cancel()
            calls?.cancel()
        }
    }

    init {
        scope.launch {
            ready()
            library.map { state ->
                state.revision?.let { Access(it, state.session) }?.takeIf { it.valid(state) }
            }.distinctUntilChanged().collectLatest { access ->
                current.value = OfflineState()
                if (access != null) {
                    while (isActive && access.valid(library.value)) {
                        try {
                            schedule(access)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            current.value = OfflineState(access, problem = "读取离线任务失败，正在重试")
                            delay(3000)
                        }
                    }
                }
            }
        }
    }

    fun usage() = disk.usage()
    fun adjustQuota(bytes: Long) = cache.adjustQuota(bytes) {
        runCatching { disk.used() }.getOrDefault(Long.MAX_VALUE)
    }
    fun space() = cache.space()

    fun cards(access: Access) = dao.cards(access.id).map {
        if (access.valid(library.value)) it else emptyList()
    }

    private suspend fun <T> transaction(access: Access, block: suspend () -> T) = withContext(Dispatchers.IO) {
        db.withTransaction {
            check(access.valid(library.value) && db.library().find(access.revision.scope)?.revision == access.revision)
            block().also { check(access.valid(library.value)) }
        }
    }

    private suspend fun change(access: Access, block: suspend () -> Unit) {
        lock.withLock { transaction(access, block) }
        signal()
    }

    suspend fun taskCards(access: Access, ids: Set<String>) = transaction(access) {
        ids.chunked(400).flatMap { dao.taskCards(access.id, it) }.associateBy { it.videoId }
    }

    fun binding(access: Access) = db.sync().binding(access.id)

    suspend fun lists(access: Access) = transaction(access) {
        if (db.sync().position(access.id)?.isolated == true) emptyList() else db.playlists().active(access.id)
    }

    suspend fun automatic(access: Access, original: List<Playlist>, selected: Set<String>) = change(access) {
        check(db.sync().position(access.id)?.isolated != true)
        val active = db.playlists().active(access.id).associateBy { it.playlistId }
        for (row in original) {
            val enabled = row.playlistId in selected
            if (row.autoOffline == enabled) continue
            val latest = active.getValue(row.playlistId)
            check(latest.localId == row.localId && latest.revision == row.revision && latest.epoch == row.epoch)
            db.playlists().write(latest.copy(autoOffline = enabled, revision = latest.revision + 1))
        }
    }

    private suspend fun choices(access: Access, source: Playlist?): List<DownloadChoice> {
        if (source != null) {
            check(db.sync().position(access.id)?.isolated != true)
            val latest = db.playlists().find(access.id, source.playlistId)
            check(source.localId == access.id && latest?.activeName != null &&
                latest.revision == source.revision && latest.epoch == source.epoch)
        }
        return dao.choices(access.id, source?.playlistId)
    }

    suspend fun preview(access: Access, source: Playlist?) = transaction(access) {
        DownloadPreview(access, source, choices(access, source))
    }

    suspend fun submit(preview: DownloadPreview) = change(preview.access) {
        val selected = preview.rows.map { it.asset.videoId }.toSet()
        check(selected.isNotEmpty() && selected.size == preview.rows.size)
        val latest = choices(preview.access, preview.source).filter { it.asset.videoId in selected }
        check(latest == preview.rows)
        for (batch in latest.chunked(400)) {
            dao.allowBatch(preview.access.id, batch.map { it.asset.videoId })
            dao.enqueue(batch.map { DownloadTask(it.asset, true) })
        }
    }

    suspend fun control(access: Access, rows: List<DownloadTask>, action: TaskAction) = change(access) {
        val latest = dao.tasks(access.id).associateBy { it.token }
        val auto = if (action == TaskAction.CANCEL) dao.automatic(access.id).toSet() else emptySet()
        val changes = mutableListOf<DownloadTask>()
        for (row in rows) {
            val task = latest[row.token] ?: continue
            if (!action.accepts(task.status) || !action.accepts(row.status)) continue
            val command = when (action) {
                TaskAction.PAUSE -> OfflineCommand.PAUSE
                TaskAction.CANCEL -> OfflineCommand.CANCEL
                else -> OfflineCommand.CONTINUE
            }
            val next = task.control(command, task.asset.videoId in auto)
            if (next == null) dao.drop(task) else changes += next
        }
        for (batch in changes.chunked(400)) dao.enqueue(batch)
    }

    private suspend fun eligible(id: String): Set<String> {
        val now = System.currentTimeMillis()
        return dao.ages(id).filter { it.eligible(now) }.mapTo(mutableSetOf()) { it.videoId }
    }

    suspend fun inactive(access: Access) = transaction(access) { eligible(access.id) }

    suspend fun manage(access: Access, rows: List<OfflineFile>, shortcut: Set<String>, update: Boolean) = change(access) {
        val files = dao.files(access.id).associateBy { it.asset.videoId }
        val tasks = dao.tasks(access.id).associateBy { it.asset.videoId }
        val assets = if (update) dao.assets(access.id).associateBy { it.videoId } else emptyMap()
        val stale = if (shortcut.isEmpty()) emptySet() else shortcut - eligible(access.id)
        for (row in rows) {
            val video = row.asset.videoId
            check(files[video] == row && video !in stale)
            val task = tasks[video]
            if (update) {
                val asset = assets.getValue(video)
                check(!asset.sameVersion(row.asset) && (task == null || task.status == CANCELLED))
                dao.save(DownloadTask(asset, true))
            } else {
                dao.exclude(Exclusion(access.id, video))
                dao.remove(row)
                if (task != null) dao.drop(task)
            }
        }
    }

    fun command(access: Access, video: String, command: OfflineCommand, token: String? = null) = scope.launch {
        try {
            lock.withLock {
                db.withTransaction {
                    if (!access.valid(library.value)) return@withTransaction
                    val id = access.id
                    val task = dao.task(id, video)
                    val file = dao.file(id, video)
                    when (command) {
                        OfflineCommand.DOWNLOAD -> {
                            val asset = db.film(access.revision, video)?.asset ?: return@withTransaction
                            dao.allow(id, video)
                            plan(asset, task, file, auto = false, manual = true)?.let { dao.save(it) }
                        }
                        OfflineCommand.REMOVE -> if (file != null && file.token == token) {
                            dao.exclude(Exclusion(id, video))
                            dao.remove(file)
                            if (task != null) dao.drop(task)
                        }
                        else -> if (task != null && task.token == token) {
                            val next = task.control(command, dao.requested(id, video))
                            if (next == null) dao.drop(task) else dao.save(next)
                        }
                    }
                    check(access.valid(library.value))
                }
            }
            signal()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            current.update { if (it.access == access) it.copy(problem = "操作失败，请重试") else it }
        }
    }

    private suspend fun schedule(access: Access) = coroutineScope {
        val workers = mutableMapOf<String, Worker>()
        val id = access.id
        val assets = dao.assets(id).associateBy { it.videoId }
        // 发布时和实际播放前做摘要校验，启动只核对可读性与长度，避免遍历读取数十 GB。
        val invalid = dao.files(id).filterNot { row ->
            disk.media(row).let { it.isFile && it.canRead() && it.length() == row.asset.size }
        }
        db.withTransaction {
            if (!access.valid(library.value)) return@withTransaction
            for (file in invalid) if (dao.file(id, file.asset.videoId) == file) dao.remove(file)
            for (task in dao.tasks(id)) {
                val written = disk.part(task).resumeOffset(task.written, task.asset.size)
                dao.save(task.copy(written = written).recover(online()))
            }
        }
        launch { dao.sources(id).distinctUntilChanged().collect { signal() } }
        var connected = online()
        var pressure = cache.downloadPressure()
        try {
            while (isActive && access.valid(library.value)) {
                workers.entries.removeAll { it.value.job.isCompleted }
                val tasks = lock.withLock {
                    reconcile(access, assets, workers.keys, connected)
                }
                val selected = runnable(tasks, pressure.blocked, pressure.prefetch)
                cache.manualKeys = selected.filter { it.manual }.map { videoKey(access.revision.scope, it.asset) }.toSet()
                val selectedKeys = selected.map { it.token }
                workers.filterKeys { it !in selectedKeys }.values.forEach { it.stop() }
                for (task in selected) {
                    if (task.token in workers || workers.size >= 2) continue
                    val worker = Worker()
                    workers[task.token] = worker
                    worker.job = launch(start = CoroutineStart.LAZY) {
                        transfer(access, task, worker)
                    }
                    worker.job.invokeOnCompletion { signal() }
                    worker.job.start()
                }
                do {
                    val event = withTimeoutOrNull(300) { wake.receive() }
                    val previous = connected
                    val before = pressure
                    connected = online()
                    if (previous && !connected) workers.values.forEach { it.calls?.cancel() }
                    pressure = cache.downloadPressure()
                } while (event == null && previous == connected && before == pressure)
            }
        } finally {
            cache.manualKeys = emptySet()
            workers.values.forEach { it.stop() }
        }
    }

    private suspend fun reconcile(
        access: Access, assets: Map<String, Asset>, active: Set<String>, connected: Boolean,
    ): List<DownloadTask> {
        val id = access.id
        val snapshot = db.withTransaction {
            if (!access.valid(library.value)) return@withTransaction null
            val files = dao.files(id).associateBy { it.asset.videoId }
            val before = dao.tasks(id).associateBy { it.asset.videoId }
            val auto = dao.automatic(id).toSet()
            val tasks = mutableMapOf<String, DownloadTask>()
            for (video in before.keys + auto) {
                val old = before[video]
                var next = plan(assets[video], old, files[video], video in auto)
                if (next != null && next.token !in active) next = next.recover(connected)
                if (next != old) {
                    if (next != null) dao.save(next) else if (old != null) dao.drop(old)
                }
                if (next != null && next.status != CANCELLED) tasks[video] = next
            }
            val updates = files.filter { (key, file) -> key in assets && !file.asset.sameVersion(assets[key]) }.keys
            OfflineState(access, files, tasks, updates, dao.excluded(id).toSet())
        } ?: return emptyList()
        val live = snapshot.files.values.map(disk::media) + snapshot.tasks.values.map(disk::part)
        disk.sweep(id, live.toSet())
        if (access.valid(library.value)) current.value = snapshot.copy(
            completeBytes = snapshot.files.values.sumOf { it.asset.size },
            partialBytes = snapshot.tasks.values.sumOf { it.written }, pendingBytes = disk.pending())
        return snapshot.tasks.values.toList()
    }

    private suspend fun checked(access: Access, task: DownloadTask): DownloadTask {
        val video = task.asset.videoId
        val latest = dao.task(access.id, video)
        if (latest == null || !latest.accepts(task, access, library.value,
                latest.manual || dao.requested(access.id, video))) throw YieldDownload()
        return latest
    }

    private suspend fun transfer(access: Access, task: DownloadTask, worker: Worker) {
        val asset = task.asset
        val key = videoKey(access.revision.scope, asset)
        val gate = cache.gate(key)
        val job = currentCoroutineContext().job
        val part = disk.part(task)
        val generation = cache.epoch
        fun verify() {
            job.ensureActive()
            if (!access.valid(library.value) || cache.blocked) throw YieldDownload()
        }
        var acquired = false
        try {
            while (!gate.tryAcquire(100, TimeUnit.MILLISECONDS)) job.ensureActive()
            acquired = true
            cache.pin(key)
            cache.beginDownload(key, worker::stop)
            verify()
            part.parentFile?.mkdirs()
            val start = part.resumeOffset(task.written, asset.size)
            if (!cache.reserveDownload(task.token, asset.size - start, disk::used)) throw NoSpace()
            db.withTransaction { dao.save(checked(access, task).copy(status = RUNNING, written = start)) }
            signal()
            RandomAccessFile(part, "rw").use { out ->
                out.seek(start)
                copyGaps(asset.size, start, { offset, buffer ->
                    runCatching { cache.read(key, offset, asset.size, buffer) }.getOrDefault(offset - asset.size)
                }, {
                    if (!online()) throw StreamFailure(Problem.NETWORK)
                    val target = db.film(access.revision, asset.videoId)?.asset
                    if (target == null || !asset.sameVersion(target)) throw YieldDownload()
                    val link = resolve(access.revision, target)
                    verify()
                    if (link.size != asset.size) throw Corrupt()
                    val group = StreamCalls(link)
                    worker.calls = group
                    verify()
                    group.stream()
                }, ::verify) { offset, buffer, length, network ->
                    job.ensureActive()
                    cache.writeDownload(task.token, length) { out.write(buffer, 0, length) }
                    if (network) runCatching {
                        cache.write(key, asset.size, generation, reserve(cache.carDevice), offset, buffer, length)
                    }
                    val written = offset + length
                    db.withTransaction { dao.save(checked(access, task).copy(written = written)) }
                    current.update { state ->
                        val row = state.tasks[asset.videoId]
                        if (state.access != access || !access.valid(library.value) || row?.token != task.token) state else state.copy(
                            tasks = state.tasks + (asset.videoId to row.copy(written = written)),
                            partialBytes = state.partialBytes + written - row.written)
                    }
                }
                out.fd.sync()
            }
            val film = db.film(access.revision, asset.videoId) ?: throw YieldDownload()
            val file = OfflineFile(asset, task.token, film.title, film.author, film.publishedAtSec, System.currentTimeMillis())
            lock.withLock {
                checked(access, task)
                disk.stage(task, file)
                db.withTransaction {
                    val latest = checked(access, task)
                    if (!asset.sameVersion(db.film(access.revision, asset.videoId)?.asset)) throw YieldDownload()
                    dao.publish(file)
                    dao.drop(latest)
                    if (!access.valid(library.value)) throw YieldDownload()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is Corrupt) runCatching { cache.discardCorrupt(key) }
            val problem = (e as? StreamFailure)?.problem ?: (e as? ConnectionFailure)?.problem
            val status = when {
                e is YieldDownload -> QUEUED
                e is NoSpace || e.message?.contains("ENOSPC") == true -> SPACE
                problem == Problem.NETWORK && !online() -> WAITING
                else -> FAILED
            }
            val message = when {
                e is Corrupt -> "文件校验失败"
                problem == Problem.NETWORK -> "网络中断"
                problem != null -> "读取原件失败"
                else -> "写入文件失败"
            }
            db.withTransaction {
                val row = dao.task(access.id, asset.videoId)
                if (row?.token == task.token && row.status in listOf(QUEUED, RUNNING) && access.valid(library.value)) {
                    if (e is Corrupt) part.delete()
                    dao.save(row.copy(status = status, error = message.takeIf { status == FAILED },
                        written = if (e is Corrupt) 0 else minOf(part.length(), row.written)))
                }
            }
        } finally {
            worker.calls?.cancel()
            cache.releaseDownload(task.token)
            if (acquired) {
                cache.endDownload(key)
                try { cache.unpin(key) } finally { gate.release() }
            }
        }
    }

    override suspend fun find(revision: HomeRevision, id: String): LocalCopy? = withContext(Dispatchers.IO) {
        val access = Access(revision, library.value.session)
        if (!access.valid(library.value)) return@withContext null
        val row = dao.file(access.id, id) ?: return@withContext null
        val file = disk.media(row)
        val valid = try {
            file.verified(row.asset) { coroutineContext.ensureActive() }
        } catch (_: java.io.IOException) {
            return@withContext null
        }
        if (!valid) {
            db.withTransaction { if (dao.file(access.id, id) == row) dao.remove(row) }
            signal()
            return@withContext null
        }
        val film = db.film(revision, id)?.copy(asset = row.asset)
            ?: Film(row.asset, row.title, row.author, emptyList(), row.publishedAtSec)
        if (!access.valid(library.value) || dao.file(access.id, id) != row) return@withContext null
        LocalCopy(film, file, { disk.retain(file) }, { disk.release(file); signal() })
    }

    override suspend fun ids(revision: HomeRevision): List<String> {
        val access = Access(revision, library.value.session)
        if (!access.valid(library.value)) return emptyList()
        return dao.fileIds(access.id).takeIf { access.valid(library.value) }.orEmpty()
    }
}
