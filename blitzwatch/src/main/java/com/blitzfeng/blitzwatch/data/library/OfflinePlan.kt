package com.blitzfeng.blitzwatch.data.library

import com.blitzfeng.blitzwatch.data.library.DownloadStatus.*

internal data class Access(val revision: HomeRevision, val session: Long) {
    val id get() = revision.localId
    fun valid(state: LibraryState) = !state.loginRequired && state.session == session &&
        state.scope == revision.scope && state.revision == revision
}

internal data class OfflineState(
    val access: Access? = null,
    val files: Map<String, OfflineFile> = emptyMap(),
    val tasks: Map<String, DownloadTask> = emptyMap(),
    val updates: Set<String> = emptySet(),
    val excluded: Set<String> = emptySet(),
    val completeBytes: Long = 0,
    val partialBytes: Long = 0,
    val pendingBytes: Long = 0,
    val problem: String? = null,
)

internal enum class OfflineCommand { DOWNLOAD, PAUSE, CONTINUE, CANCEL, REMOVE }

/** 取消自动任务只抑制当前需求，全部自动来源消失后清掉。手动移除的排除单独保存。 */
internal fun plan(
    asset: Asset?, old: DownloadTask?, file: OfflineFile?, auto: Boolean, manual: Boolean = false,
): DownloadTask? {
    if (asset == null || asset.sameVersion(file?.asset)) return null
    if (!manual && !auto && old?.manual != true) return null
    val keepManual = manual || old?.manual == true
    if (old == null || !asset.sameVersion(old.asset) || manual && old.status == CANCELLED) {
        return DownloadTask(asset, keepManual, status = if (!manual && old?.status == PAUSED) PAUSED else QUEUED)
    }
    return old.copy(asset = asset, manual = keepManual)
}

internal fun DownloadTask.control(command: OfflineCommand, auto: Boolean): DownloadTask? = when (command) {
    OfflineCommand.PAUSE -> copy(status = PAUSED)
    OfflineCommand.CONTINUE -> copy(status = QUEUED, error = null)
    OfflineCommand.CANCEL -> if (auto) DownloadTask(asset, false, status = CANCELLED) else null
    else -> error("无效的任务操作")
}

internal fun DownloadTask.recover(online: Boolean) = when (status) {
    RUNNING -> copy(status = QUEUED)
    WAITING -> if (online) copy(status = QUEUED) else this
    else -> this
}

internal fun runnable(tasks: List<DownloadTask>, blocked: Boolean, prefetch: Boolean): List<DownloadTask> {
    if (blocked) return emptyList()
    val ready = tasks.filter { it.status == QUEUED || it.status == RUNNING }
    val manual = ready.filter { it.manual }
    return (if (manual.isNotEmpty() || prefetch) manual else ready).take(2)
}

internal fun DownloadTask.accepts(callback: DownloadTask, access: Access, state: LibraryState, automatic: Boolean) =
    access.valid(state) && asset.localId == access.id && token == callback.token && asset.sameVersion(callback.asset) &&
        (status == QUEUED || status == RUNNING) && (manual || automatic)
