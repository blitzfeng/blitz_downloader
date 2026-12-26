package com.blitzfeng.blitzwatch.data.library

import androidx.room.withTransaction
import com.blitzfeng.blitzwatch.data.connection.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class PlaylistSync(
    private val db: WatchDatabase, private val id: String, private val session: PlaylistSession,
    private val current: () -> Boolean, private val phase: (String) -> Unit = {},
) {
    private val sync = db.sync()
    private val local = db.playlists()
    private val projection = SyncProjection(db, id)
    private val api = session.api
    private var received = 0
    private var sent = 0

    private suspend fun checkActive() {
        currentCoroutineContext().ensureActive()
        if (!current()) fail(Problem.UNLOCK)
    }

    private suspend fun commit(block: suspend () -> Unit) {
        session.guard {
            db.withTransaction {
                checkActive()
                block()
                checkActive()
            }
        }
    }

    private suspend fun authorize(): PlaylistAccess {
        phase("检查列表授权")
        session.guard { checkActive() }
        val a = api.access()
        checkActive()
        val old = sync.position(id)
        if (old != null && old.space != a.space) {
            // 改绑不改变本机数据归属。重开仍隐藏原空间，直到原绑定再次成功拉取。
            if (!old.isolated) commit {
                if (sync.position(id) != old) throw SyncFailure(SyncIssue.SPACE)
                sync.invalidatePreviews(id)
                sync.write(old.copy(isolated = true, bindingRevision = old.bindingRevision + 1))
            }
            throw SyncFailure(SyncIssue.SPACE)
        }
        return a
    }

    private suspend fun pull(a: PlaylistAccess, full: Boolean = false) {
        phase("接收列表")
        var initial = true
        do {
            checkActive()
            val before = sync.position(id)
            val snapshot = full || before == null || before.generation != a.generation || initial && before.cursor > a.head
            val page = if (snapshot) api.snapshot(a) else api.changes(a, requireNotNull(before).cursor)
            commit {
                if (sync.position(id) != before) throw SyncFailure(SyncIssue.RESYNC)
                projection.apply(a, page, snapshot, before)
            }
            initial = false
            received += page.events.size
        } while (page.more)
    }

    private suspend fun freeze(a: PlaylistAccess): PendingEdit? {
        var next: PendingEdit? = null
        var blocked: SyncIssue? = null
        commit {
            val op = local.pending(id).firstOrNull() ?: return@commit
            val frozen = sync.frozen(op.operationId)
            if (frozen?.problem != null) throw SyncFailure(SyncIssue.valueOf(frozen.problem))
            val row = sync.confirmed(id, op.playlistId)
            val invalid = when {
                frozen != null -> frozen.generation != a.generation
                op.kind == "create" -> row != null || op.baseVersion != null
                else -> row == null || op.baseVersion == null || op.baseVersion !in 1..row.version
            }
            if (invalid) {
                val issue = if (row == null && op.kind == "restore") SyncIssue.EXPIRED else SyncIssue.REVIEW
                projection.block(op, a, issue)
                blocked = issue
            } else {
                if (frozen == null) sync.write(Submission(op.operationId, a.generation, basisEpoch = row?.deletionEpoch))
                next = op
            }
        }
        blocked?.let { throw SyncFailure(it) }
        return next
    }

    private suspend fun acknowledge(a: PlaylistAccess, op: PendingEdit, receipt: Receipt) = commit {
        val key = op.playlistId
        val confirmed = sync.confirmed(id, key)
        if (confirmed == null || confirmed.version < receipt.version ||
            receipt.conflict?.let { sync.confirmed(id, it)?.conflictOf != key } == true)
            throw SyncFailure(SyncIssue.RESPONSE)
        if (op.kind == "delete" && !receipt.applied && receipt.conflict == null &&
            sync.frozen(op.operationId)?.basisEpoch == confirmed.deletionEpoch - 1) {
            projection.resetDevice(key)
        }
        check(sync.acknowledge(id, op.operationId) == 1)
        val chain = local.pending(id).filter { it.playlistId == key }
        var exact = confirmed.version == receipt.version && receipt.conflict == null &&
            receipt.version == (op.baseVersion ?: 0) + 1 && receipt.applied
        val members = if (chain.isEmpty()) emptyMap() else sync.members(id, key).associateBy { it.videoId }
        for (next in chain) {
            check(sync.frozen(next.operationId) == null)
            if (receipt.conflict != null || (confirmed.deletedAt != null) != (next.kind == "restore") ||
                confirmed.version != receipt.version) {
                projection.block(next, a, SyncIssue.REVIEW)
                return@commit
            }
            val args = local.arguments(id, next.operationId)
            if (next.kind == "append") {
                // 前驱合并已纳入另一端的追加。只调整尚未冻结的参数，绝不把后续旧移除改成新关系。
                val (existing, fresh) = args.partition { it.videoId in members }
                if (fresh.isEmpty()) {
                    check(sync.acknowledge(id, next.operationId) == 1)
                    exact = false
                    continue
                }
                local.dropArguments(existing)
                local.updateArguments(fresh.mapIndexed { i, item -> item.copy(ordinal = members.size + i) })
            } else if (!exact || args.any {
                    it.relation != next.operationId && members[it.videoId]?.relation != it.relation
                }) {
                projection.block(next, a, SyncIssue.REVIEW)
                return@commit
            }
            sync.advance(next.operationId, confirmed.version)
            return@commit
        }
        projection.project(setOf(key))
    }

    suspend fun run(): String {
        var a = authorize()
        try {
            pull(a)
        } catch (e: SyncFailure) {
            if (e.issue != SyncIssue.RESYNC) throw e
            a = authorize()
            pull(a, true)
        }
        if (a.writable) while (true) {
            val op = freeze(a) ?: break
            phase("提交列表")
            val receipt = try {
                val args = local.arguments(id, op.operationId)
                session.guard { checkActive() }
                api.post(a, op, args)
            } catch (e: SyncFailure) {
                if (e.issue.permanent || e.issue == SyncIssue.RESYNC) {
                    commit { projection.block(op, a, if (e.issue == SyncIssue.RESYNC) SyncIssue.REVIEW else e.issue) }
                    if (e.issue == SyncIssue.RESYNC || e.issue == SyncIssue.EXPIRED) pull(authorize(), true)
                }
                throw e
            }
            // 回执不移动游标。即使进程此时退出，重试仍使用同一组冻结行。
            try {
                pull(a.copy(head = requireNotNull(sync.position(id)).cursor))
            } catch (e: SyncFailure) {
                if (e.issue != SyncIssue.RESYNC) throw e
                val checked = authorize()
                pull(checked, true)
                if (checked.generation != a.generation) throw e
            }
            acknowledge(a, op, receipt)
            sent++
        }
        if (sent > 0) {
            val latest = authorize()
            if (latest.generation != a.generation) {
                pull(latest, true)
                throw SyncFailure(SyncIssue.RESYNC)
            }
            a = latest
        }
        commit {
            sync.write(requireNotNull(sync.position(id)).copy(success = System.currentTimeMillis(), backup = a.backup))
        }
        return (if (a.writable) "列表可读写" else "列表只读") + " · 接收 $received 条 · 提交 $sent 条"
    }
}
