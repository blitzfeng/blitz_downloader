package com.blitzfeng.blitzwatch.data.library

import com.blitzfeng.blitzwatch.data.connection.*

// 调用者持有 Room 事务。服务镜像和本机草稿分开，存在待办时用户继续编辑本机版本。
internal class SyncProjection(private val db: WatchDatabase, private val id: String) {
    private val sync = db.sync()
    private val local = db.playlists()

    suspend fun apply(access: PlaylistAccess, page: Page, snapshot: Boolean, before: SyncPosition?) {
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
            for (row in sync.lists(id)) {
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
            if (!snapshot && event.version != (old?.version ?: 0) + 1 && row != null)
                throw SyncFailure(SyncIssue.RESYNC)
            if (!replacing && old != null && row != null &&
                (old.deletionEpoch > row.epoch || old.version > row.version ||
                    old.deletedAt == null && row.deleted != null && old.deletionEpoch == row.epoch))
                throw SyncFailure(SyncIssue.RESPONSE)
            if (row == null && old != null && event.version <= old.version) throw SyncFailure(SyncIssue.RESPONSE)
            changed.add(key)
            sync.clearConfirmed(id, key)
            if (row == null) {
                reset.add(key)
                sync.forget(id, key)
                continue
            }
            if (replacing || row.epoch != (old?.deletionEpoch ?: 0L)) reset.add(key)
            sync.write(ConfirmedList(id, key, row.version, row.name, row.manual, row.epoch, row.deleted, row.source))
            sync.write(row.members.mapIndexed { index, m -> ConfirmedItem(id, key, index, m.video, m.relation) })
            if (row.source != null && old == null) sync.log(SyncRecord(localId = id, at = System.currentTimeMillis(),
                reason = "冲突副本", summary = "原表 ${row.source.take(8)} · 副本 ${key.take(8)}"))
        }
        for (key in reset) {
            val p = local.find(id, key) ?: continue
            // 本机删除已经使旧播放来源失效，回执不能再递增一次。
            val counted = pending[key]?.any { it.kind == "delete" } == true
            val purged = sync.confirmed(id, key) == null
            if (purged) pending[key]?.firstOrNull()?.let { block(it, access, SyncIssue.EXPIRED) }
            local.write(p.copy(activeName = if (purged) null else p.activeName, epoch = if (counted) p.epoch else p.epoch + 1, recent = false,
                autoOffline = false, revision = p.revision + 1))
        }
        if (changed.isNotEmpty()) project(changed)
        sync.write(SyncPosition(id, access.space, access.generation, page.cursor, before?.success, access.backup))
    }

    suspend fun block(op: PendingEdit, access: PlaylistAccess, issue: SyncIssue) {
        val prior = sync.frozen(op.operationId)
        sync.write(Submission(op.operationId, prior?.generation ?: access.generation, issue.name))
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
            val name = labels[key] ?: row.name
            local.write(p.copy(name = name, activeName = labels[key], serverVersion = row.version,
                manual = row.manual, revision = p.revision + 1, recent = p.recent && row.deletedAt == null,
                autoOffline = p.autoOffline && row.deletedAt == null))
            local.writeItems(sync.members(id, key).map { Membership(id, key, it.videoId, it.relation, it.ordinal) })
        }
    }
}
