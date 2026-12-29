package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.library.*
import kotlin.random.Random
import com.blitzfeng.blitzwatch.data.connection.homeSource

internal const val OFFLINE_SOURCE = "已离线"

internal class Selection(
    val revision: HomeRevision,
    val session: Long,
    private val query: VideoQuery,
    val selected: String,
    val point: PlaybackPoint? = null,
    val jump: Boolean = false,
    val cold: Boolean = false,
    private val prepared: PlaylistStart? = null,
    private val offlineIds: List<String>? = null,
    private val homeIds: List<String>? = null,
) {
    val resume get() = prepared?.resume ?: point?.takeUnless { jump || it.intent == PlayIntent.ENDED }

    suspend fun resolve(library: MediaLibraryRepository, settings: WatchSettings): PlaybackQueue? {
        if (homeIds != null) {
            if (!Access(revision, session).valid(library.state.value)) return null
            if (point != null && !point.matches(library.film(revision, selected)?.asset)) return null
            val source = revision.scope.homeSource ?: return null
            return PlaybackQueue.start(homeIds, selected, settings.shuffle, settings.loop, source.title)
        }
        if (offlineIds != null) {
            if (!Access(revision, session).valid(library.state.value)) return null
            return PlaybackQueue.start(offlineIds, selected, settings.shuffle, settings.loop, OFFLINE_SOURCE)
        }
        if (query.playlist != null) {
            val lists = library.playlists(revision, session)
            val start = prepared?.also { lists.verify(it) } ?: lists.start(query, selected) ?: return null
            val source = start.name + if (start.origin.filtered) " · 表内筛选" else " · 播放列表"
            val previous = start.previous
            val ids = start.ids
            val order = when {
                start.resume != null && previous != null && previous.original == ids && previous.shuffled == settings.shuffle ->
                    previous.ids
                settings.shuffle -> listOf(start.selected) + ids.filterNot { it == start.selected }.shuffled()
                else -> ids
            }
            return PlaybackQueue.restore(Round(source, ids, order, settings.shuffle, origin = start.origin),
                start.selected, start.resume?.pass ?: 1, settings.loop)
        }
        if (point != null) {
            if (point.localId != revision.localId) return null
            val round = library.viewing.restore(point, session) ?: return null
            val id = when {
                jump -> selected
                resume != null -> point.videoId
                else -> round.ids.first()
            }
            return PlaybackQueue.restore(round, id, resume?.pass ?: 1, settings.loop)
        }
        val ids = library.orderedIds(revision, query) ?: return null
        if (library.state.value.session != session) return null
        val source = buildList {
            if (query.keyword.isNotBlank()) add("搜索")
            if (query.author != null) add("作者")
            if (query.tags.isNotEmpty()) add("标签")
            if (query.liked) add("喜欢")
            if (query.collected) add("收藏")
            if (query.watched != Watched.ANY) add(if (query.watched == Watched.SEEN) "已看" else "未看")
        }.joinToString(" · ").ifEmpty { "全部短视频" }
        return PlaybackQueue.start(ids, selected, settings.shuffle, settings.loop, source)
    }
}

// 每次自然重播也更换实例。只有对应这一遍的结束事件有权推进队列。
internal class Turn(val index: Int, val id: String, val pass: Long)

internal class PlaybackQueue private constructor(
    initial: Round, index: Int, pass: Long, private var loop: Boolean, private val random: Random,
) {
    var round = initial
        private set
    private val ids get() = round.ids
    var turn = Turn(index, ids[index], pass)
        private set
    var ended = false
        private set
    var wantsPlay = true
        private set
    val size get() = ids.size
    val previous get() = turn.index > 0 || loop
    val next get() = turn.index < ids.lastIndex || loop

    private var following: Round? = null

    fun modes(shuffle: Boolean, repeat: Boolean) {
        if (shuffle != round.shuffled || loop != repeat) following = null
        loop = repeat
        if (shuffle == round.shuffled) return
        val prefix = ids.take(turn.index + 1)
        val played = prefix.toHashSet()
        val remaining = round.original.filterNot { it in played }
        round = Round(round.source, round.original, prefix + if (shuffle) remaining.shuffled(random) else remaining,
            shuffle, origin = round.origin)
    }

    fun pause() { wantsPlay = false }

    fun play() {
        if (ended) {
            turn = Turn(0, ids.first(), 1)
            ended = false
        }
        wantsPlay = true
    }

    private fun nextRound(): Round {
        following?.let { return it }
        val order = round.original.toMutableList()
        if (round.shuffled) order.shuffle(random)
        if (size > 1 && order.first() == ids.last()) {
            java.util.Collections.swap(order, 0, if (round.shuffled) random.nextInt(1, size) else 1)
        }
        return Round(round.source, round.original, order, round.shuffled, origin = round.origin).also { following = it }
    }

    fun preview(count: PlayCount): String? {
        if (ended || size == 1 || count.times == null) return null
        return ids.getOrNull(turn.index + 1) ?: if (loop) nextRound().ids.first() else null
    }

    class Candidate(val order: Round, val index: Int) {
        val id get() = order.ids[index]
    }

    // 扫描不修改游标。跨轮只生成一次排列，已在旧轮尾部查过的作品不再查。
    fun candidates(forward: Boolean) = sequence {
        val start = turn.index
        val current = round
        val indices = if (forward) start + 1..current.ids.lastIndex else start - 1 downTo 0
        for (index in indices) yield(Candidate(current, index))
        if (loop) {
            val next = if (forward) nextRound() else current
            val remaining = if (forward) next.ids.indices else current.ids.lastIndex downTo start
            for (index in remaining) yield(Candidate(next, index))
        }
    }.distinctBy { it.id }

    fun move(forward: Boolean) = candidates(forward).firstOrNull()?.let { accept(it) } ?: false

    fun accept(candidate: Candidate): Boolean {
        if (candidate.order !== round) following = null
        round = candidate.order
        return select(candidate.index)
    }

    fun jump(id: String) = select(ids.indexOf(id))

    private fun select(target: Int): Boolean {
        if (target !in ids.indices) return false
        turn = Turn(target, ids[target], 1)
        if (ended) {
            ended = false
            wantsPlay = true
        }
        return true
    }

    fun complete(source: Turn, count: PlayCount): Boolean {
        if (source !== turn || ended || !wantsPlay) return false
        if (count.times == null || turn.pass < count.times) {
            turn = Turn(turn.index, turn.id, turn.pass + 1)
        } else if (!move(true)) {
            ended = true
            pause()
        }
        return true
    }

    companion object {
        fun start(
            ids: List<String>, selected: String, shuffle: Boolean = false, loop: Boolean = false,
            source: String = "全部短视频", random: Random = Random.Default,
        ): PlaybackQueue? {
            if (selected !in ids) return null
            val original = ids.toList()
            val order = if (shuffle) listOf(selected) + original.filterNot { it == selected }.shuffled(random) else original
            return restore(Round(source, original, order, shuffle), selected, 1, loop, random)
        }

        fun restore(round: Round, id: String, pass: Long, loop: Boolean, random: Random = Random.Default) =
            round.ids.indexOf(id).takeIf { it >= 0 && pass > 0 }?.let { PlaybackQueue(round, it, pass, loop, random) }
    }
}
