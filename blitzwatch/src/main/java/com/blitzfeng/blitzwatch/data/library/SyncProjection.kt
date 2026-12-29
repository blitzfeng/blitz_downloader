package com.blitzfeng.blitzwatch.data.library

import com.blitzfeng.blitzwatch.data.connection.*

// 调用者持有 Room 事务。服务镜像和本机草稿分开，存在待办时用户继续编辑本机版本。
internal class SyncProjection(private val db: WatchDatabase, private val id: String) {
    private val sync = db.sync()
    private val local = db.playlists()

    private fun requireResponse(valid: Boolean) {
        if (!valid) throw SyncFailure(SyncIssue.RESPONSE)
    }

    private suspend fun validateEvent(event: Event, old: ConfirmedList?, snapshot: Boolean, replacing: Boolean) {
        val row = event.row
        if (!snapshot) {
            val previous = old?.version ?: 0L
            requireResponse(previous < Long.MAX_VALUE && event.version == previous + 1)
        }
        if (row == null) {
            requireResponse(!snapshot && old?.deletedAt != null)
            return
        }
        requireResponse(row.id == event.id && row.version == event.version &&
            validDeletionCycle(row.version, row.epoch, row.deleted))
        if (replacing || old == null) return
        requireResponse(old.conflictOf == row.source && row.version >= old.version && row.epoch >= old.deletionEpoch)
        val delta = row.version - old.version
        val cycles = row.epoch - old.deletionEpoch
        if (delta == 0L) {
            requireResponse(snapshot && row.deleted == old.deletedAt && row.name == old.name && row.manual == old.manual &&
                sync.members(id, row.id).map { RemoteMember(it.videoId, it.relation) } == row.members)
        } else if (delta == 1L) {
            // 仅允许活动编辑、活动转删除、删除转恢复。服务不能直接修改回收站中的表。
            when {
                old.deletedAt != null -> requireResponse(row.deleted == null && cycles == 0L &&
                    row.manual == old.manual && sync.members(id, row.id).map { RemoteMember(it.videoId, it.relation) } == row.members)
                row.deleted != null -> requireResponse(cycles == 1L)
                else -> requireResponse(cycles == 0L)
            }
        } else {
            // 跨页快照可能漏掉完整周期，仍需容纳所有删除、恢复所需的最少版本数。
            val available = delta - (if (old.deletedAt != null) 1 else 0) + (if (row.deleted != null) 1 else 0)
            requireResponse(cycles <= available / 2 && (row.deleted == null || cycles > 0))
        }
    }

    suspend fun resetDevice(key: String, purged: Boolean = false) {
        val p = local.find(id, key) ?: return
        local.forgetTarget(id, key)
        local.write(p.copy(activeName = if (purged) null else p.activeName, epoch = p.epoch + 1,
            recent = false, autoOffline = false, revision = p.revision + 1))
    }

    suspend fun apply(access: PlaylistAccess, page: Page, snapshot: Boolean, before: SyncPosition?) {
        requireResponse(before == sync.position(id) && (before == null || before.space == access.space))
        if (!snapshot) requireResponse(before != null && before.generation == access.generation &&
            page.cursor >= before.cursor && page.cursor - before.cursor == page.events.size.toLong() &&
            (!page.more || page.events.isNotEmpty()))
        val changed = linkedSetOf<String>()
        val reset = hashSetOf<String>()
        val replacing = before != null && (before.generation != access.generation || page.cursor < before.cursor)
        val pending = local.pending(id).groupBy { it.playlistId }
        if (replacing) {
            sync.log(SyncRecord(localId = id, at = System.currentTimeMillis(), reason = "服务恢复",
                summary = "已重取完整快照，请核对列表及本机未提交的编辑"))
            for (chain in pending.values) block(chain.first(), access, SyncIssue.REVIEW)
        }
        if (snapshot) {
            val present = page.events.mapTo(hashSetOf()) { it.id }
            val prior = sync.lists(id)
            if (!replacing && page.cursor == before?.cursor) {
                // 同代同游标快照只能重放，不能凭空增加、升级或清除列表。
                val versions = prior.associate { it.playlistId to it.version }
                requireResponse(versions.size == page.events.size && present.size == versions.size &&
                    page.events.all { versions[it.id] == it.version })
            }
            for (row in prior) {
                if (row.playlistId !in present) {
                    changed.add(row.playlistId)
                    reset.add(row.playlistId)
                    sync.clearConfirmed(id, row.playlistId)
                    sync.forget(id, row.playlistId)
                }
            }
        }
        for (event in page.events) {
            val key = event.id
            val old = sync.confirmed(id, key)
            val row = event.row
            validateEvent(event, old, snapshot, replacing)
            changed.add(key)
            sync.clearConfirmed(id, key)
            if (row == null) {
                reset.add(key)
                sync.forget(id, key)
                continue
            }
            // 本机删除已在编辑事务内清过一次。只有同代已冻结、基于同一版本的删除
            // 才可能是本机回声。若实际回执为 unchanged，确认事务会补做远端重置。
            val delete = pending[key]?.firstOrNull()?.takeIf { it.kind == "delete" }
            val frozen = delete?.let { sync.frozen(it.operationId) }
            val ownCycle = old != null && old.deletedAt == null && row.deleted != null &&
                delete?.baseVersion == old.version && frozen?.generation == access.generation &&
                frozen.problem == null && frozen.basisEpoch == old.deletionEpoch && row.epoch == old.deletionEpoch + 1
            val remoteRestore = old?.deletedAt != null && row.deleted == null && delete != null && frozen != null
            if (replacing || remoteRestore || (!ownCycle && row.epoch != (old?.deletionEpoch ?: 0L))) reset.add(key)
            sync.write(ConfirmedList(id, key, row.version, row.name, row.manual, row.epoch, row.deleted, row.source))
            sync.write(row.members.mapIndexed { index, m -> ConfirmedItem(id, key, index, m.video, m.relation) })
            if (row.source != null && old == null) sync.log(SyncRecord(localId = id, at = System.currentTimeMillis(),
                reason = "冲突副本", summary = "原表 ${row.source.take(8)} · 副本 ${key.take(8)}"))
        }
        for (key in reset) {
            val purged = sync.confirmed(id, key) == null
            if (purged) pending[key]?.firstOrNull()?.let { block(it, access, SyncIssue.EXPIRED) }
            resetDevice(key, purged)
        }
        if (changed.isNotEmpty()) project(changed)
        sync.write(SyncPosition(id, access.space, access.generation, page.cursor, before?.success, access.backup,
            bindingRevision = before?.bindingRevision ?: 0))
    }

    suspend fun block(op: PendingEdit, access: PlaylistAccess, issue: SyncIssue) {
        val prior = sync.frozen(op.operationId)
        sync.write((prior ?: Submission(op.operationId, access.generation)).copy(problem = issue.name))
    }

    suspend fun project(changed: Set<String>) {
        val pending = local.pending(id).mapTo(hashSetOf()) { it.playlistId }
        val rows = sync.lists(id)
        val active = rows.filter { it.deletedAt == null }
        if (active.distinctBy { it.name }.size != active.size) throw SyncFailure(SyncIssue.RESPONSE)
        val visible = local.active(id).associateBy { it.playlistId }
        val names = visible.values.filter { it.playlistId in pending }.mapTo(hashSetOf()) { it.name }
        val targets = rows.associateBy { it.playlistId }
        val updates = changed.minus(pending).toMutableSet()
        val labels = mutableMapOf<String, String>()
        // 同名草稿占用本机唯一键时仅调整远端显示名，不入队。释放后自动恢复原名。
        for (row in active.sortedBy { it.playlistId }) {
            if (row.playlistId in pending) continue
            var label = row.name
            var index = 0
            while (!names.add(label)) label = "${row.name}（服务端 ${++index}）"
            labels[row.playlistId] = label
            if (visible[row.playlistId]?.activeName != label) updates.add(row.playlistId)
        }
        updates.forEach { sync.release(id, it) }
        for (key in updates) {
            val row = targets[key]
            sync.clearItems(id, key, all = row == null)
            if (row == null) {
                sync.remove(id, key)
                continue
            }
            val p = local.find(id, key) ?: Playlist(id, key, row.name, local.nextCreation(id), row.manual)
            if (row.deletedAt != null) local.forgetTarget(id, key)
            val name = labels[key] ?: row.name
            local.write(p.copy(name = name, activeName = labels[key], serverVersion = row.version,
                manual = row.manual, revision = p.revision + 1, recent = p.recent && row.deletedAt == null,
                autoOffline = p.autoOffline && row.deletedAt == null))
            local.writeItems(sync.members(id, key).map { Membership(id, key, it.videoId, it.relation, it.ordinal) })
        }
    }
}
