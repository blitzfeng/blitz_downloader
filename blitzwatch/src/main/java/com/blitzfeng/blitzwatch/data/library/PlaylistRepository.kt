package com.blitzfeng.blitzwatch.data.library

import androidx.room.withTransaction
import com.blitzfeng.blitzwatch.data.connection.localPlaylists
import com.blitzfeng.blitzwatch.data.connection.shortLibraryId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal class PlaylistConflict(message: String = "列表已变化，请重新打开") : Exception(message)
internal data class PlaylistStart(val origin: Origin, val name: String, val ids: List<String>, val selected: String,
    val point: PlaybackPoint?, val previous: Round?, val version: Long) {
    val resume get() = point?.takeIf { it.intent != PlayIntent.ENDED && it.videoId == selected }
}
internal data class Removal(val localId: String, val list: String, val epoch: Long, val operation: String,
    val positions: Map<String, Int>, val binding: Long)
internal data class QuickAddition(val localId: String, val list: String, val name: String, val video: String,
    val operation: String?, val binding: Long)
internal data class Assignment(val localId: String, val video: String, val relations: Map<String, String>, val binding: Long)

private fun uuid() = UUID.randomUUID().toString()

// 实例固定在打开页面时的库与会话。写入前和提交前都复核，不能把旧弹层的选择套到新库。
internal class PlaylistRepository(
    private val database: () -> WatchDatabase,
    val revision: HomeRevision,
    val session: Long,
    private val state: () -> LibraryState,
) {
    private val id = revision.localId
    private fun valid() = state().let {
        !it.loginRequired && it.session == session && it.scope == revision.scope && it.revision == revision
    }

    fun binding() = database().sync().binding(id)
    private suspend fun bindingRevision() = database().sync().position(id)?.bindingRevision ?: 0L

    fun observe() = database().playlists().observe(id)
        .map { if (valid()) it else emptyList() }.distinctUntilChanged()

    private suspend fun <T> transaction(block: suspend PlaylistDao.() -> T): T = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            if (!valid() || db.library().find(revision.scope)?.revision != revision) throw PlaylistConflict()
            if (db.sync().position(id)?.isolated == true) throw PlaylistConflict("授权空间已更改，请核对原绑定")
            val result = db.playlists().block()
            if (!valid()) throw PlaylistConflict()
            result
        }
    }

    private suspend fun PlaylistDao.current(list: String, version: Long? = null, deleted: Boolean = false) =
        find(id, list)?.takeIf { (it.activeName == null) == deleted && (version == null || it.revision == version) }
            ?: throw PlaylistConflict()

    private suspend fun PlaylistDao.checkedName(input: String, except: String? = null): String {
        val name = input.trim()
        if (name.isEmpty()) throw PlaylistConflict("请输入列表名称")
        if (!com.blitzfeng.blitzwatch.data.connection.validLabel(name)) throw PlaylistConflict("名称不能含地址或控制字符")
        if (active(id).any { it.name == name && it.playlistId != except }) throw PlaylistConflict("名称已存在，请改名")
        return name
    }

    // 参数按作品分行，避免大列表单个 JSON 超过 CursorWindow。新增关系用 (操作 ID, 作品 ID) 标识。
    private suspend fun PlaylistDao.commit(
        row: Playlist, kind: String, operation: String = uuid(), changes: List<Membership> = emptyList(),
        name: String? = null, manual: Long? = null,
    ) {
        write(row.copy(revision = row.revision + 1))
        writeItems(changes)
        if (revision.scope.localPlaylists) return
        enqueue(PendingEdit(operationId = operation, localId = id, playlistId = row.playlistId,
            baseVersion = row.serverVersion, kind = kind, name = name, manual = manual))
        arguments(changes.map { EditArgument(operation, it.videoId, it.relation, it.ordinal) })
    }

    private suspend fun PlaylistDao.newList(
        input: String, videos: List<String>, auto: Boolean, remember: Boolean = true,
    ): String {
        val name = checkedName(input)
        val list = uuid()
        val op = uuid()
        val created = nextCreation(id)
        val row = Playlist(id, list, name, created, created, autoOffline = auto && revision.scope.shortLibraryId == null)
        commit(row, "create", op, videos.distinct().mapIndexed { i, v -> Membership(id, list, v, op, i) },
            name, created)
        if (remember && videos.isNotEmpty()) rememberTarget(QuickTarget(id, list))
        return list
    }

    suspend fun create(name: String, videos: List<String> = emptyList(), auto: Boolean = false) =
        transaction { newList(name, videos, auto) }

    // 只替换被拒绝的恢复请求，沿用队列位置。后继编辑仍依赖这次恢复的确认。
    suspend fun correctRestore(list: String, revision: Long, input: String) = transaction {
        val row = find(id, list)?.takeIf { it.revision == revision } ?: throw PlaylistConflict()
        val chain = pending(id).filter { it.playlistId == list }
        val op = chain.firstOrNull()?.takeIf { it.kind == "restore" } ?: throw PlaylistConflict()
        val sync = database().sync()
        val rejected = sync.frozen(op.operationId) ?: throw PlaylistConflict()
        val base = sync.confirmed(id, list) ?: throw PlaylistConflict()
        if (rejected.problem != "NAME" || rejected.generation != sync.position(id)?.generation ||
            base.version != op.baseVersion || base.deletedAt == null || base.deletionEpoch != rejected.basisEpoch)
            throw PlaylistConflict("删除周期已变化，请重新同步核对")
        if (System.currentTimeMillis() >= base.deletedAt + 2592000000L)
            throw PlaylistConflict("已到预计期限，请同步核对")
        val name = checkedName(input, list)
        if (name == op.name || sync.lists(id).any { it.deletedAt == null && it.name == name })
            throw PlaylistConflict("名称已存在，请改名")
        check(sync.acknowledge(id, op.operationId) == 1)
        enqueue(op.copy(operationId = uuid(), name = name))
        val display = if (chain.drop(1).any { it.name != null }) row.name else name
        write(row.copy(name = display, activeName = row.activeName?.let { display }, revision = revision + 1))
        SyncProjection(database(), id).project(emptySet())
    }

    // 用户确认后，将当前草稿整体另存，原表回到最后一次服务状态。新身份不会复用失败请求。
    suspend fun preserve(list: String, version: Long, name: String) = transaction {
        val row = find(id, list)?.takeIf { it.revision == version } ?: throw PlaylistConflict()
        val chain = pending(id).filter { it.playlistId == list }
        val db = database()
        val first = chain.firstOrNull() ?: throw PlaylistConflict()
        if (db.sync().frozen(first.operationId)?.problem == null) throw PlaylistConflict()
        val videos = items(id, row.playlistId).filter { it.ordinal != null }.map { it.videoId }
        chain.forEach { check(db.sync().acknowledge(id, it.operationId) == 1) }
        SyncProjection(db, id).project(setOf(list))
        newList(name, videos, false)
    }

    suspend fun automatic(list: String, version: Long, enabled: Boolean) = transaction {
        if (enabled && revision.scope.shortLibraryId != null) throw PlaylistConflict()
        val row = current(list, version)
        write(row.copy(autoOffline = enabled, revision = row.revision + 1))
    }

    suspend fun start(query: VideoQuery, selected: String? = null, point: PlaybackPoint? = null) = transaction {
        val row = current(requireNotNull(query.playlist))
        val origin = Origin(row.playlistId, row.epoch, query.filtered)
        val db = database()
        val ids = if (query.filtered) db.orderedIds(revision, query) ?: throw PlaylistConflict()
            else items(id, row.playlistId).filter { it.ordinal != null }.map { it.videoId }
        val old = point?.let {
            if (it.localId != id || it.purpose != origin.purpose || query.filtered) throw PlaylistConflict()
            db.round(it) ?: throw PlaylistConflict()
        }
        val resume = point?.takeUnless { it.intent == PlayIntent.ENDED }
        val target = when {
            resume != null -> {
                val remaining = ids.toHashSet()
                requireNotNull(old).ids.asSequence().drop(resume.ordinal).firstOrNull { it in remaining }
            }
            selected != null -> selected.takeIf { it in ids }
            else -> ids.firstOrNull()
        } ?: return@transaction null
        PlaylistStart(origin, row.name, ids, target, point, old, row.revision)
    }

    suspend fun verify(start: PlaylistStart) = transaction {
        current(start.origin.playlistId, start.version)
        start.point?.let { if (database().viewing().point(id, it.purpose) != it) throw PlaylistConflict() }
    }

    suspend fun rename(list: String, version: Long, input: String) = transaction {
        val row = current(list, version)
        val name = checkedName(input, list)
        if (name != row.name) commit(row.copy(name = name, activeName = name), "rename", name = name)
    }

    suspend fun delete(list: String, version: Long) = transaction {
        val row = current(list, version)
        commit(row.copy(activeName = null, recent = false, autoOffline = false, epoch = row.epoch + 1), "delete")
        forgetTarget(id, list)
    }

    suspend fun restore(list: String, version: Long, input: String) = transaction {
        val row = current(list, version, deleted = true)
        val dao = database().sync()
        val chain = pending(id).filter { it.playlistId == list }
        if (chain.firstOrNull()?.let { dao.frozen(it.operationId)?.problem } == "EXPIRED")
            throw PlaylistConflict("已过期，请在数据同步中核对")
        val deleted = dao.confirmed(id, list)?.deletedAt?.takeUnless { chain.any { it.kind == "delete" } }
        if (deleted != null && System.currentTimeMillis() >= deleted + 2592000000L)
            throw PlaylistConflict("已到预计期限，请同步核对")
        val name = checkedName(input)
        commit(row.copy(name = name, activeName = name, autoOffline = false), "restore", name = name)
    }

    suspend fun sortLists(before: List<String>, after: List<String>) = transaction {
        val rows = active(id)
        if (rows.map { it.playlistId } != before || after.size != before.size || after.toSet() != before.toSet())
            throw PlaylistConflict()
        val byId = rows.associateBy { it.playlistId }
        val tied = rows.distinctBy { it.manual }.size != rows.size
        after.forEachIndexed { i, key ->
            val row = byId.getValue(key)
            val manual = if (tied) i + 1L else rows[i].manual
            if (row.manual != manual) commit(row.copy(manual = manual), "order", manual = manual)
        }
    }

    suspend fun members(list: String, version: Long) = transaction {
        current(list, version)
        videos(id, list)
    }

    private suspend fun PlaylistDao.append(row: Playlist, videos: List<String>, remember: Boolean = true): String? {
        val present = items(id, row.playlistId).filter { it.ordinal != null }.mapTo(hashSetOf()) { it.videoId }
        val start = present.size
        val op = uuid()
        val changes = videos.filter { present.add(it) }.mapIndexed { i, v ->
            Membership(id, row.playlistId, v, op, start + i)
        }
        if (changes.isEmpty()) return null
        commit(row, "append", op, changes)
        if (remember) rememberTarget(QuickTarget(id, row.playlistId))
        return op
    }

    suspend fun add(list: String, version: Long, videos: List<String>) = transaction {
        append(current(list, version), videos)
    }

    // 写差量，移除记录保留原关系身份供重放，本机墓碑保存移除操作 ID。
    private suspend fun PlaylistDao.arrange(row: Playlist, order: List<String>, kind: String): Removal? {
        val old = items(id, row.playlistId).filter { it.ordinal != null }.associateBy { it.videoId }
        val keep = order.toSet()
        if (keep.size != order.size || !old.keys.containsAll(keep)) throw PlaylistConflict()
        val op = uuid()
        val removed = old.filterKeys { it !in keep }
        val changes = order.mapIndexedNotNull { i, key ->
            old.getValue(key).takeUnless { it.ordinal == i }?.copy(ordinal = i)
        } + removed.values.map { it.copy(ordinal = null) }
        if (changes.isEmpty()) return null
        commit(row, kind, op, changes)
        if (removed.isEmpty()) return null
        writeItems(removed.values.map { it.copy(ordinal = null, relation = op) })
        return Removal(id, row.playlistId, row.epoch, op, removed.mapValues { it.value.ordinal!! }, bindingRevision())
    }

    suspend fun save(list: String, version: Long, order: List<String>) = transaction {
        arrange(current(list, version), order, "edit")
    }

    suspend fun undo(removal: Removal) = transaction {
        if (removal.localId != id || removal.binding != bindingRevision()) throw PlaylistConflict()
        val row = current(removal.list)
        if (row.epoch != removal.epoch) throw PlaylistConflict()
        val all = items(id, removal.list)
        val waiting = all.filter { it.ordinal == null && it.relation == removal.operation }.associateBy { it.videoId }
        val kept = all.filter { it.ordinal != null }.iterator()
        val op = uuid()
        val changes = mutableListOf<Membership>()
        var index = 0
        fun put(item: Membership) {
            if (item.ordinal != index) changes += item.copy(ordinal = index)
            index++
        }
        for ((key, position) in removal.positions.entries.sortedBy { it.value }) {
            val item = waiting[key] ?: continue
            while (index < position && kept.hasNext()) put(kept.next())
            put(item.copy(relation = op))
        }
        while (kept.hasNext()) put(kept.next())
        if (changes.isNotEmpty()) commit(row, "undo", op, changes)
    }

    suspend fun clean(list: String, preview: List<PlaylistVideo>) = transaction {
        val row = current(list)
        val keys = preview.filter { it.available == false }.associate { it.videoId to it.relation }
        val latest = videos(id, list)
        val keep = latest.filterNot { it.available == false && keys[it.videoId] == it.relation }
        arrange(row, keep.map { it.videoId }, "clean")
        latest.size - keep.size
    }

    private suspend fun PlaylistDao.assignments(video: String) =
        Assignment(id, video, memberships(id, video).associate { it.playlistId to it.relation }, bindingRevision())

    suspend fun assignment(video: String) = transaction { assignments(video) }

    suspend fun assign(before: Assignment, selected: Set<String>, create: String? = null, auto: Boolean = false) = transaction {
        if (before.localId != id || before != assignments(before.video)) throw PlaylistConflict()
        for (list in before.relations.keys - selected) {
            val row = current(list)
            arrange(row, items(id, list).filter { it.ordinal != null && it.videoId != before.video }
                .map { it.videoId }, "edit")
        }
        // 仅有一张表真正新增时才更新偏好，不能让多选集合的迭代顺序决定下一次快加。
        val additions = selected - before.relations.keys
        val unique = additions.size + (if (create == null) 0 else 1) == 1
        for (list in additions) append(current(list), listOf(before.video), remember = unique)
        if (create != null) newList(create, listOf(before.video), auto, remember = unique)
    }

    suspend fun quick(video: String): QuickAddition? = transaction {
        val target = quickTarget(id) ?: return@transaction null
        val operation = append(target, listOf(video), remember = false)
        QuickAddition(id, target.playlistId, target.name, video, operation, bindingRevision())
    }

    // 目标为空表示撤销。更改和新建与撤回同事务，重复添加没有撤销资格。
    suspend fun change(receipt: QuickAddition, target: String? = null, create: String? = null, auto: Boolean = false) = transaction {
        if (receipt.localId != id || target == receipt.list) return@transaction
        if (receipt.binding != bindingRevision()) throw PlaylistConflict()
        val row = current(receipt.list)
        val members = items(id, receipt.list).filter { it.ordinal != null }
        val member = members.singleOrNull { it.videoId == receipt.video } ?: throw PlaylistConflict()
        if (receipt.operation != null && member.relation != receipt.operation) throw PlaylistConflict()
        if (create != null) newList(create, listOf(receipt.video), auto)
        else if (target != null) append(current(target), listOf(receipt.video))
        if (receipt.operation != null) {
            arrange(row, members.filterNot { it.videoId == receipt.video }.map { it.videoId }, "edit")
        }
    }
}
